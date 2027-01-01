package com.azime.input.core.keyboard

import android.content.Context
import com.azime.input.core.workshop.WorkshopOptions as Options
import android.content.SharedPreferences
import com.azime.input.data.keyboard.KeyboardPages
import com.azime.input.data.model.KeyboardLayout
import com.google.gson.Gson
import java.io.File

/**
 * 键盘布局管理器。
 *
 * 职责：
 * - 持有内置布局（[KeyboardPages.qwerty] / [KeyboardPages.symbols]）；
 * - 用户自定义布局以 JSON 形式持久化在 `filesDir/keyboards/<name>.json`，
 *   启动时全量加载进内存（键盘进程生命周期内不再读盘）；
 * - 维护「当前主键盘」指针（SharedPreferences），可指向内置或自定义布局。
 *
 * 线程模型：所有读写走 [lock]；`mainLayout()/symbolLayout()` 只读内存缓存，
 * 供 Compose 直接调用（布局变更发生在 Service 初始化阶段，无需响应式刷新）。
 */
object KeyboardManager {

    private const val DIR_NAME = "keyboards"
    private const val PREFS_NAME = "keyboard_prefs"
    private const val PREF_ACTIVE_MAIN = "active_main_layout"
    private const val PREF_PREFERRED_PAGE = "preferred_page"
    private const val PREF_KEY_HEIGHT_DP = "key_height_dp"
    private const val PREF_BAR_HEIGHT_DP = "bar_height_dp"
    private const val PREF_BAR_ENABLED = "bar_enabled"
    private const val PREF_TOOLBAR_ITEMS = "toolbar_items"
    private const val DEFAULT_MAIN = "qwerty"
    private const val DEFAULT_PAGE = "symbols"
    private const val DEFAULT_KEY_HEIGHT_DP = 46
    private const val DEFAULT_BAR_HEIGHT_DP = 48

    /** 布局名仅允许字母/数字/下划线/连字符，直接用作文件名。 */
    private val namePattern = Regex("[A-Za-z0-9_-]{1,64}")

    private val gson = Gson()
    private val lock = Any()

    private lateinit var dir: File
    private lateinit var prefs: SharedPreferences

    /** name -> 用户自定义布局。 */
    private val customs = LinkedHashMap<String, KeyboardLayout>()

    @Volatile
    private var activeMain: String = DEFAULT_MAIN

    /** 专用页保留名：symbols/numpad/emoji 有专用渲染，不允许激活为主键盘布局（防编辑器副本劫持主键盘）。 */
    val ReservedPageNames: Set<String> = setOf("symbols", "numpad", "emoji")

    @Volatile
    private var preferredPage: String = DEFAULT_PAGE

    // ── 生命周期 ─────────────────────────────────────────────

    fun initialize(context: Context) {
        synchronized(lock) {
            dir = File(context.filesDir, DIR_NAME)
            dir.mkdirs()
            prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            activeMain = (prefs.getString(PREF_ACTIVE_MAIN, DEFAULT_MAIN) ?: DEFAULT_MAIN)
                .takeUnless { it in ReservedPageNames } ?: DEFAULT_MAIN
            preferredPage = prefs.getString(PREF_PREFERRED_PAGE, DEFAULT_PAGE) ?: DEFAULT_PAGE
            reloadCustomsLocked()
        }
    }

    private fun reloadCustomsLocked() {
        customs.clear()
        val files = dir.listFiles { f -> f.isFile && f.extension == "json" } ?: return
        for (file in files) {
            val layout = runCatching {
                gson.fromJson(file.readText(), KeyboardLayout::class.java)
            }.getOrNull()
            // 损坏/非法的 JSON 直接删除，回退内置布局
            if (layout == null || layout.name.isBlank() || layout.rows.isEmpty()) {
                file.delete()
                continue
            }
            // 轮19.158：**不再按 rev 丢弃同名自定义** ✗ —— 编辑器完全接管内置布局后，
            // 用户对内置布局的自定义（键宽/键位/长按/删键）必须跨版本保留 ✓
            //（原逻辑：builtin.rev > custom.rev 即删自定义 ✗ 用户删掉的键被"加回来" ✗ 实测 ✓）
            customs[layout.name] = layout
        }
    }

    // ── 布局获取（Compose 渲染路径） ──────────────────────────

    /** 当前主键盘布局：自定义覆盖优先，否则按名字回退内置，最终兜底 qwerty。 */
    fun mainLayout(): KeyboardLayout = synchronized(lock) {
        val raw = customs[activeMain]
            ?: builtinByName(activeMain)
            ?: builtinByName(DEFAULT_MAIN)
            ?: KeyboardPages.qwerty
        if(isWorkshop()) raw else migrateSpaceGesture(raw)
    }

    /**
     * 轮19.42：**空格手势迁移**。
     *
     * 需求变更：空格「长按切中英」→「**上滑**切中英」。
     * 但用户设备上已保存的**自定义布局 JSON** 里仍是旧的 `longClick = "toggle_ascii"`，
     * 它会覆盖内置定义 ⇒ 只改内置不生效（用户反馈"仍是长按切换"）。
     * 这里在加载时做一次无副作用迁移：空格键若 longClick 是 toggle_ascii，就搬到 swipeUp。
     */
    private fun migrateSpaceGesture(layout: KeyboardLayout): KeyboardLayout {
        var changed = false
        val rows = layout.rows.map { row ->
            val keys = row.keys.map { k ->
                if (k.code == "space" && k.longClick == "toggle_ascii") {
                    // 旧定义（长按切中英）→ 迁到上滑；长按空出来给"连发空格"（渲染层按 KeyType.SPACE 连发）
                    changed = true
                    k.copy(longClick = null, swipeUp = "toggle_ascii")
                } else {
                    k
                }
            }
            if (changed) row.copy(keys = keys) else row
        }
        return if (changed) layout.copy(rows = rows) else layout
    }

    /** 符号页布局（内置；后续可扩展为自定义符号页）。 */
    /** 符号页布局。轮19.158：**尊重自定义** ✓（原来直接返回内置 ✗ 编辑器改了不生效 ✗） */
    fun symbolLayout(): KeyboardLayout = loadLayout("symbols") ?: KeyboardPages.symbols

    /** 九宫格数字布局。轮19.158：同上 ✓（实际渲染仍是 NumpadPane 专用 Pane ✓ 布局驱动 ✓） */
    fun numpadLayout(): KeyboardLayout = loadLayout("numpad") ?: KeyboardPages.numpad

    /** 按页面名取布局；emoji 页由 UI 层专门渲染，返回 null。 */
    /**
     * 横屏键高（轮19.17 定稿）：**废弃横屏分体布局**（qwertyLand 不再使用），
     * 横屏仍用竖屏布局，只把键高限低——竖屏键高 × 0.75（降低 25%），钳位 26~48dp。
     */
    fun landscapeKeyHeightDp(): Int =
        (keyHeightDp() * 0.75f).toInt().coerceIn(26, 48)

    fun layoutFor(page: String): KeyboardLayout? = when (page) {
        "main" -> mainLayout()
        "symbols" -> symbolLayout()
        "numpad" -> numpadLayout()
        else -> null
    }

    /** 符号键切换的默认键盘页（symbols/numpad/emoji）。 */
    fun preferredPage(): String = preferredPage

    fun setPreferredPage(page: String) {
        synchronized(lock) {
            preferredPage = page
            prefs.edit().putString(PREF_PREFERRED_PAGE, page).apply()
        }
    }

    // ── 键盘尺寸（设置页滑杆可调） ──────────────────────────

    fun keyHeightDp(): Int = prefs.getInt(PREF_KEY_HEIGHT_DP, DEFAULT_KEY_HEIGHT_DP)

    fun setKeyHeightDp(dp: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_KEY_HEIGHT_DP, dp.coerceIn(36, 64)).apply() }
    }

    /** 增高行（键盘底部空行）高度，范围 1-72dp。 */
    fun barHeightDp(): Int = prefs.getInt(PREF_BAR_HEIGHT_DP, DEFAULT_BAR_HEIGHT_DP)

    fun setBarHeightDp(dp: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_BAR_HEIGHT_DP, dp.coerceIn(1, 72)).apply() }
    }

    /** 增高行开关：关闭时工具栏/候选栏回落为紧凑高度（38dp）。 */
    fun barEnabled(): Boolean = prefs.getBoolean(PREF_BAR_ENABLED, false)

    fun setBarEnabled(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_BAR_ENABLED, v).apply() }
    }

    /** 空格键自定义显示文本：空 = 显示当前方案名（默认）。 */
    private const val PREF_SPACE_LABEL = "space_label"

    fun spaceLabel(): String = prefs.getString(PREF_SPACE_LABEL, "") ?: ""

    private const val PREF_SPACE_LABEL_OFFSET = "space_label_offset"

    /**
     * 轮19.30：空格键自定义文本的**水平偏移**（dp，-80~80，默认 0 = 居中）。
     * 需求：自定义文本原来只能居中，现在可左右滑动微调（设置里给滑杆）。
     */
    fun spaceLabelOffsetDp(): Int = prefs.getInt(PREF_SPACE_LABEL_OFFSET, 0).coerceIn(-80, 80)

    fun setSpaceLabelOffsetDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_SPACE_LABEL_OFFSET, v.coerceIn(-80, 80)).apply() }
    }

    /** 原样保存（反馈轮11：不再 trim——空格也是有效标签字符）。 */
    fun setSpaceLabel(v: String) {
        synchronized(lock) { prefs.edit().putString(PREF_SPACE_LABEL, v).apply() }
    }

    // ── O 圆环（轮19.6）：形状 + 上滑快捷应用 ──────────────────

    private const val PREF_RING_SHAPE = "o_ring_shape"
    private const val PREF_RING_APPS = "o_ring_apps"

    const val RING_SHAPE_RING = "ring"      // 圆形环（默认）
    const val RING_SHAPE_SQUARE = "square"  // 圆角方形环
    const val RING_SHAPE_EYE = "eye"        // 圆环 + 双眼（会随机眨眼 / 左右看）

    /** 上滑弧固定 5 个槽位。 */
    const val RING_APP_SLOTS = 5

    /** O 圆环形状：ring | square | eye。 */
    fun ringShape(): String = prefs.getString(PREF_RING_SHAPE, RING_SHAPE_RING) ?: RING_SHAPE_RING

    fun setRingShape(shape: String) {
        synchronized(lock) { prefs.edit().putString(PREF_RING_SHAPE, shape).apply() }
    }

    /** 上滑弧的 5 个应用包名（顺序 = 弧上从左到右；空串 = 该槽未设置）。 */
    fun ringApps(): List<String> {        val raw = prefs.getString(PREF_RING_APPS, "") ?: ""
        if (raw.isEmpty()) return List(RING_APP_SLOTS) { "" }
        val parts = raw.split('|')
        return List(RING_APP_SLOTS) { parts.getOrElse(it) { "" } }
    }

    fun setRingApps(list: List<String>) {
        val v = List(RING_APP_SLOTS) { list.getOrElse(it) { "" } }.joinToString("|")
        synchronized(lock) { prefs.edit().putString(PREF_RING_APPS, v).apply() }
    }

    fun setRingApp(slot: Int, pkg: String) {
        val cur = ringApps().toMutableList()
        if (slot in cur.indices) cur[slot] = pkg
        setRingApps(cur)
    }

    // ── 悬浮键盘的屏幕矩形（服务端 onComputeInsets 用：触摸穿透到 App） ──

    @Volatile var floatKbdTop: Int = -1
    @Volatile var floatKbdBottom: Int = -1

    fun setFloatKbdRect(top: Int, bottom: Int) {
        floatKbdTop = top
        floatKbdBottom = bottom
    }

    // ── 悬浮窗增强（轮19.34）：背景色 / 首选强调 / 候选数量 / 排列方向 ──

    private const val PREF_FLOAT_BG_COLOR = "float_bg_color"
    private const val PREF_FLOAT_FIRST_ACCENT = "float_first_accent"
    private const val PREF_FLOAT_CAND_COUNT = "float_cand_count"
    private const val PREF_FLOAT_ORIENT = "float_orient"

    /** 悬浮窗背景色（ARGB）；**0 = 跟随键盘工具栏底色**（默认）。 */
    fun floatBgColor(): Int = prefs.getInt(PREF_FLOAT_BG_COLOR, 0)

    fun setFloatBgColor(v: Int) { synchronized(lock) { prefs.edit().putInt(PREF_FLOAT_BG_COLOR, v).apply() } }

    /** 首选候选是否加强调色背景（默认开）。 */
    fun floatFirstAccent(): Boolean = prefs.getBoolean(PREF_FLOAT_FIRST_ACCENT, true)

    fun setFloatFirstAccent(v: Boolean) { synchronized(lock) { prefs.edit().putBoolean(PREF_FLOAT_FIRST_ACCENT, v).apply() } }

    /** 悬浮窗显示候选数量（1~9，默认 6）。 */
    fun floatCandCount(): Int = prefs.getInt(PREF_FLOAT_CAND_COUNT, 6).coerceIn(1, 9)

    fun setFloatCandCount(v: Int) { synchronized(lock) { prefs.edit().putInt(PREF_FLOAT_CAND_COUNT, v.coerceIn(1, 9)).apply() } }

    /** 候选排列：h = 横向（默认）/ v = 竖向。 */
    fun floatOrientation(): String = prefs.getString(PREF_FLOAT_ORIENT, "h") ?: "h"

    fun setFloatOrientation(v: String) { synchronized(lock) { prefs.edit().putString(PREF_FLOAT_ORIENT, if (v == "v") "v" else "h").apply() } }

    // ── 打字音效（轮19.34） ──

    private const val PREF_SOUND_ON = "sound_on"
    private const val PREF_SOUND_DIR = "sound_dir"
    private const val PREF_SOUND_FILE = "sound_file"
    private const val PREF_SOUND_VOL = "sound_vol"

    const val DEFAULT_SOUND_DIR = "/sdcard/Documents/Oime/sounds"

    /** 打字音效总开关（默认关：避免无谓开销）。 */
    fun soundEnabled(): Boolean = prefs.getBoolean(PREF_SOUND_ON, false)

    fun setSoundEnabled(v: Boolean) { synchronized(lock) { prefs.edit().putBoolean(PREF_SOUND_ON, v).apply() } }

    /** 音效文件夹（扫描其中的 mp3/ogg/wav/m4a）。 */
    fun soundDir(): String = prefs.getString(PREF_SOUND_DIR, DEFAULT_SOUND_DIR) ?: DEFAULT_SOUND_DIR

    fun setSoundDir(v: String) { synchronized(lock) { prefs.edit().putString(PREF_SOUND_DIR, v).apply() } }

    /** 选用的音效文件名（空 = 目录内第一个可用文件）。 */
    fun soundFile(): String = prefs.getString(PREF_SOUND_FILE, "") ?: ""

    fun setSoundFile(v: String) { synchronized(lock) { prefs.edit().putString(PREF_SOUND_FILE, v).apply() } }

    /** 音量 0~100（默认 60）。 */
    fun soundVolume(): Int = prefs.getInt(PREF_SOUND_VOL, 60).coerceIn(0, 100)

    fun setSoundVolume(v: Int) { synchronized(lock) { prefs.edit().putInt(PREF_SOUND_VOL, v.coerceIn(0, 100)).apply() } }

    // ── 按输入框类型自动切页（轮19.30） ──

    private const val PREF_AUTO_PAGE = "auto_page_by_input"

    /** 是否按输入框类型自动切换键盘页（数字/电话 → 九宫格；密码/邮箱/网址 → 英文）。默认开。 */
    fun autoPageByInput(): Boolean = prefs.getBoolean(PREF_AUTO_PAGE, true)

    fun setAutoPageByInput(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_AUTO_PAGE, v).apply() }
    }

    // ── 单手 / 悬浮模式（轮19.19） ──

    private const val PREF_HAND_MODE = "hand_mode"
    private const val PREF_FLOAT_KBD = "float_keyboard"
    private const val PREF_FLOATKBD_X = "float_kbd_x"
    private const val PREF_FLOATKBD_Y = "float_kbd_y"

    const val HAND_OFF = "off"
    const val HAND_LEFT = "left"
    const val HAND_RIGHT = "right"

    /** 单手模式：off / left / right（键盘缩到一侧，宽 78%）。 */
    fun handMode(): String = prefs.getString(PREF_HAND_MODE, HAND_OFF) ?: HAND_OFF

    fun setHandMode(v: String) {
        synchronized(lock) { prefs.edit().putString(PREF_HAND_MODE, v).apply() }
    }

    /** 单手模式循环：off → left → right → off。 */
    fun cycleHandMode(): String {
        val next = when (handMode()) {
            HAND_OFF -> HAND_LEFT
            HAND_LEFT -> HAND_RIGHT
            else -> HAND_OFF
        }
        setHandMode(next)
        return next
    }

    /** 悬浮模式：整个键盘缩到 86% 并可拖动（位置持久化）。 */
    /** 轮19.67：**悬浮模式已下线**，恒返回 false（保留 setter 以兼容旧偏好）。 */
    fun floatKeyboard(): Boolean = false

    private fun floatKeyboardLegacy(): Boolean = prefs.getBoolean(PREF_FLOAT_KBD, false)

    fun setFloatKeyboard(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_FLOAT_KBD, v).apply() }
    }

    fun floatKbdX(): Int = prefs.getInt(PREF_FLOATKBD_X, 0)
    fun floatKbdY(): Int = prefs.getInt(PREF_FLOATKBD_Y, 0)

    fun setFloatKbdPos(x: Int, y: Int) {
        synchronized(lock) {
            prefs.edit()
                .putInt(PREF_FLOATKBD_X, x.coerceIn(-400, 400))
                .putInt(PREF_FLOATKBD_Y, y.coerceIn(-600, 200))
                .apply()
        }
    }

    fun resetFloatKbdPos() = setFloatKbdPos(0, 0)

    // ── 复制条（轮19.17：可关闭——隐私 + 少一个剪贴板回调唤醒源） ──

    private const val PREF_CLIP_STRIP = "clip_strip_enabled"

    /** 复制条总开关：关闭后不注册剪贴板监听、不读剪贴板（默认开）。 */
    fun clipStripEnabled(): Boolean = prefs.getBoolean(PREF_CLIP_STRIP, true)

    private const val PREF_CLIP_SWIPE_DP = "clip_swipe_dp"

    /**
     * 轮19.27：复制条**左右划动消亡**的位移阈值（dp）。
     * 默认从 24dp 调到 **12dp**（用户实测 24dp 不够灵敏、经常划不到），并开放设置可调（4~60dp）。
     */
    fun clipSwipeDp(): Int = prefs.getInt(PREF_CLIP_SWIPE_DP, 12).coerceIn(4, 60)

    fun setClipSwipeDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_CLIP_SWIPE_DP, v.coerceIn(4, 60)).apply() }
    }

    fun setClipStripEnabled(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_CLIP_STRIP, v).apply() }
    }

    // ── 工具栏高度（轮19.8：用户可微调） ─────────────────────

    private const val PREF_TOOLBAR_HEIGHT = "toolbar_height_dp"

    /** 工具栏（候选行 / 工具图标行）高度 dp，默认 40。 */
    fun toolbarHeightDp(): Int = prefs.getInt(PREF_TOOLBAR_HEIGHT, 40).coerceIn(32, 72)

    fun setToolbarHeightDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_TOOLBAR_HEIGHT, v.coerceIn(32, 72)).apply() }
    }

    // ── 字号 / 外观（反馈轮9：键盘与工具栏字号分开；圆角/行距/列距可调） ──

    private const val PREF_FONT_SIZE_KEY = "font_size_key"
    private const val PREF_FONT_SIZE_BAR = "font_size_bar"
    private const val PREF_KEY_CORNER = "key_corner_dp"
    private const val PREF_ROW_GAP = "row_gap_dp"
    private const val PREF_COL_GAP = "col_gap_dp"

    /** 键盘键面字号（sp），默认 20。 */
    fun fontSizeKey(): Int = prefs.getInt(PREF_FONT_SIZE_KEY, 20)

    fun setFontSizeKey(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_FONT_SIZE_KEY, v.coerceIn(12, 30)).apply() }
    }

    /** 工具栏/候选字号（sp），默认 18。 */
    fun fontSizeBar(): Int = prefs.getInt(PREF_FONT_SIZE_BAR, 18)

    fun setFontSizeBar(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_FONT_SIZE_BAR, v.coerceIn(12, 28)).apply() }
    }

    /** 按键圆角（dp），默认 8。 */
    fun keyCornerDp(): Int = prefs.getInt(PREF_KEY_CORNER, 8)

    fun setKeyCornerDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_KEY_CORNER, v.coerceIn(0, 20)).apply() }
    }

    /** 键盘行距（dp），默认 4。 */
    fun rowGapDp(): Int = prefs.getInt(PREF_ROW_GAP, 4)

    fun setRowGapDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_ROW_GAP, v.coerceIn(1, 10)).apply() }
    }

    /** 键盘列距（dp），默认 4。 */
    fun colGapDp(): Int = prefs.getInt(PREF_COL_GAP, 4)

    fun setColGapDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_COL_GAP, v.coerceIn(1, 10)).apply() }
    }

    // ── 悬浮窗（编码预览悬浮窗，参考 trime CompositionView） ──

    private const val PREF_FLOAT_ENABLE = "float_enable"
    private const val PREF_FLOAT_MODE = "float_mode" // default | custom
    private const val PREF_FLOAT_X = "float_x_dp"
    private const val PREF_FLOAT_Y = "float_y_dp"
    private const val PREF_FLOAT_TEXT = "float_text_sp"
    private const val PREF_FLOAT_ALPHA = "float_bg_alpha"

    // ── 轮19.114：**嵌入模式**（用户需求）──
    // 打开后：**输入码写进文本输入框**（composing ✓），**候选留在工具栏** ✓，**工具栏不再显示输入码** ✓
    // —— 表现与「打开悬浮窗时」一致（悬浮窗是另一条把编码挪出工具栏的路 ✓）
    private const val PREF_EMBED = "embed_enable"
    private const val PREF_EMBED_MODE = "embed_mode"

    /** 嵌入模式（轮19.121 三态 ✓）：
     *  · `off`  —— 关闭（默认）：输入码与候选都在工具栏 ✓
     *  · `code` —— **嵌入输入码**：输入码进文本输入框 ✓，候选留工具栏 ✓
     *  · `top`  —— **嵌入首选**：**首选字进文本输入框** ✓，工具栏显示「输入码 + **次选**」✓
     */
    fun embedMode(): String {
        val m = prefs.getString(PREF_EMBED_MODE, null)
        if (m != null) return m
        // 兼容旧布尔开关 ✓：老用户开了就等价于 code 模式 ✓
        return if (prefs.getBoolean(PREF_EMBED, false)) "code" else "off"
    }

    fun setEmbedMode(v: String) {
        synchronized(lock) { prefs.edit().putString(PREF_EMBED_MODE, v).apply() }
    }

    /** 是否处于任一嵌入模式 ✓ */
    fun embedEnabled(): Boolean = embedMode() != "off"

    @Deprecated("用 setEmbedMode ✓")
    fun setEmbedEnabled(v: Boolean) = setEmbedMode(if (v) "code" else "off")

    /** 悬浮窗开关：输入时在键盘上方悬浮显示输入码（默认关）。 */
    fun floatEnabled(): Boolean = prefs.getBoolean(PREF_FLOAT_ENABLE, false)

    fun setFloatEnabled(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_FLOAT_ENABLE, v).apply() }
    }

    /** 悬浮窗模式：default=内置样式（固定位置/字号）；custom=用户自定义位置字号透明度。 */
    fun floatMode(): String = prefs.getString(PREF_FLOAT_MODE, "default") ?: "default"

    fun setFloatMode(v: String) {
        synchronized(lock) { prefs.edit().putString(PREF_FLOAT_MODE, v).apply() }
    }

    /** 悬浮窗水平位置（dp，距键盘左缘），默认 16。 */
    fun floatXDp(): Int = prefs.getInt(PREF_FLOAT_X, 16)

    fun setFloatXDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_FLOAT_X, v.coerceIn(0, 400)).apply() }
    }

    /** 悬浮窗垂直位置（dp，距键盘顶部向上），默认 100。 */
    fun floatYDp(): Int = prefs.getInt(PREF_FLOAT_Y, 100)

    fun setFloatYDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_FLOAT_Y, v.coerceIn(20, 400)).apply() }
    }

    /** 悬浮窗字号（sp），默认 22。 */
    fun floatTextSp(): Int = prefs.getInt(PREF_FLOAT_TEXT, 22)

    fun setFloatTextSp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_FLOAT_TEXT, v.coerceIn(14, 40)).apply() }
    }

    /** 悬浮窗背景不透明度（0-100），默认 92。 */
    fun studioData() = prefs.getString("studio_v2", "{}").orEmpty()
    fun studioRev() = prefs.getInt("studio_rev",0)
    fun saveStudio(data: String, name: String, enabled: Boolean) {
        prefs.edit().putString("studio_v2",data).putInt("studio_rev",studioRev()+1)
            .putString("last_float_png",name).putString("float_art_png",if(enabled) name else "")
            .apply { if (enabled) putBoolean(PREF_FLOAT_ENABLE,true) }.apply()
    }
    fun lastArt() = prefs.getString("last_float_png", "明日香.png") ?: "明日香.png"
    fun artLeft(name: String) = prefs.getInt("float_left_$name", 2).coerceIn(0,80)
    fun setArtLeft(name: String, v: Int) { prefs.edit().putInt("float_left_$name", v).apply() }
    fun saveArtChoice(name: String) { prefs.edit().putString("last_float_png", name).apply() }
    fun artName() = prefs.getString("float_art_png", "").orEmpty()
    fun artDelay() = prefs.getInt("float_art_delay", 600).coerceIn(0,2000)
    fun artTop(name: String) = prefs.getInt("float_art_top_$name", com.azime.input.ui.keyboard.FloatArt.top(name)).coerceIn(0,90)
    fun setArt(name: String) { prefs.edit().putString("float_art_png",name).apply() }
    fun setArtDelay(ms: Int) { prefs.edit().putInt("float_art_delay", ms).apply() }
    fun setArtTop(name: String, value: Int) { prefs.edit().putInt("float_art_top_$name",value).apply() }
    fun floatBgAlpha(): Int = prefs.getInt(PREF_FLOAT_ALPHA, 92)

    fun setFloatBgAlpha(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_FLOAT_ALPHA, v.coerceIn(20, 100)).apply() }
    }

    /**
     * 九宫格滑键符号带（空格分隔自定义；空 = 内置默认符号）。
     * 示例："！ @ 。 、 ？" —— 以空格切分，每段一个符号。
     */
    private const val PREF_SLIDER_SYMBOLS = "numpad_slider_symbols"

    fun sliderSymbols(): List<String> {
        val raw = prefs.getString(PREF_SLIDER_SYMBOLS, "")?.trim() ?: ""
        if (raw.isEmpty()) return com.azime.input.data.keyboard.KeyboardPages.NumpadSliderSymbols
        // 轮19.3：存的是「旧版默认符号带」（中文标点）时视为未自定义 → 用新默认（+ - * / = ？ ！）
        if (raw.replace(Regex("\\s+"), "") == LEGACY_DEFAULT_SLIDER_SYMBOLS.replace(Regex("\\s+"), "")) {
            return com.azime.input.data.keyboard.KeyboardPages.NumpadSliderSymbols
        }
        val list = raw.split(Regex("\\s+")).filter { it.isNotBlank() }
        return list.ifEmpty { com.azime.input.data.keyboard.KeyboardPages.NumpadSliderSymbols }
    }

    /** 旧版默认符号带（15 项中文标点）；仅用于识别「未自定义」的旧存档。 */
    private const val LEGACY_DEFAULT_SLIDER_SYMBOLS =
        "、 。 ， ！ ？ ： ； ～ · … — （ ） 《 》"

    fun setSliderSymbols(raw: String) {
        synchronized(lock) { prefs.edit().putString(PREF_SLIDER_SYMBOLS, raw.trim()).apply() }
    }

    fun sliderSymbolsRaw(): String = prefs.getString(PREF_SLIDER_SYMBOLS, "") ?: ""

    /**
     * 符号提示显示开关：长按符号角标 + 四向滑动预览，各自独立。
     * 关闭时动作仍执行，只是不在键面上显示提示文字。
     */
    private const val PREF_HINT_LONG = "hint_long"
    private const val PREF_HINT_UP = "hint_up"
    private const val PREF_HINT_DOWN = "hint_down"
    private const val PREF_HINT_LEFT = "hint_left"
    private const val PREF_HINT_RIGHT = "hint_right"

    private fun hintPref(key: String, default: Boolean = true): Boolean =
        prefs.getBoolean(key, default)

    private fun setHintPref(key: String, v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(key, v).apply() }
    }

    fun hintLong(): Boolean = hintPref(PREF_HINT_LONG)
    fun hintUp(): Boolean = hintPref(PREF_HINT_UP)
    fun hintDown(): Boolean = hintPref(PREF_HINT_DOWN)
    fun hintLeft(): Boolean = hintPref(PREF_HINT_LEFT)
    fun hintRight(): Boolean = hintPref(PREF_HINT_RIGHT)

    fun setHintLong(v: Boolean) = setHintPref(PREF_HINT_LONG, v)
    fun setHintUp(v: Boolean) = setHintPref(PREF_HINT_UP, v)
    fun setHintDown(v: Boolean) = setHintPref(PREF_HINT_DOWN, v)
    fun setHintLeft(v: Boolean) = setHintPref(PREF_HINT_LEFT, v)
    fun setHintRight(v: Boolean) = setHintPref(PREF_HINT_RIGHT, v)

    // ── 按键响应时间（反馈轮10：用户自行微调） ──────────────

    private const val PREF_LONG_PRESS_MS = "long_press_ms"
    private const val PREF_REPEAT_START_MS = "repeat_start_ms"
    private const val PREF_REPEAT_MS = "repeat_interval_ms"
    private const val PREF_SWIPE_THRESHOLD_DP = "swipe_threshold_dp"

    /** 长按触发时间 ms（默认 180，100-1000）。 */
    fun longPressMs(): Int = prefs.getInt(PREF_LONG_PRESS_MS, 180)

    fun setLongPressMs(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_LONG_PRESS_MS, v.coerceIn(100, 1000)).apply() }
    }

    /** 连发起动延时 ms（默认 150，50-500）。 */
    fun repeatStartMs(): Int = prefs.getInt(PREF_REPEAT_START_MS, 150)

    fun setRepeatStartMs(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_REPEAT_START_MS, v.coerceIn(50, 500)).apply() }
    }

    /** 连发间隔 ms（默认 45，20-200）。 */
    fun repeatIntervalMs(): Int = prefs.getInt(PREF_REPEAT_MS, 45)

    fun setRepeatIntervalMs(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_REPEAT_MS, v.coerceIn(20, 200)).apply() }
    }

    /** 滑动手势触发距离 dp（默认 30，10-80）。 */
    fun swipeThresholdDp(): Int = prefs.getInt(PREF_SWIPE_THRESHOLD_DP, 30)

    fun setSwipeThresholdDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_SWIPE_THRESHOLD_DP, v.coerceIn(10, 80)).apply() }
    }

    /**
     * 轮19.55：**一键恢复键盘默认外观** —— 键高 / 工具栏高度 / 字号（键盘+工具栏）/ 按键圆角 /
     * 行距 / 列距 / 键盘左右边距 / 四向与长按提示偏移，全部回到出厂默认。返回是否成功。
     */
    fun resetKeyboardGeometry() {
        synchronized(lock) {
            prefs.edit()
                .putInt(PREF_KEY_HEIGHT_DP, DEFAULT_KEY_HEIGHT_DP)
                .putInt(PREF_BAR_HEIGHT_DP, DEFAULT_BAR_HEIGHT_DP)
                .putInt(PREF_FONT_SIZE_KEY, 20)
                .putInt(PREF_FONT_SIZE_BAR, 18)
                .putInt(PREF_KEY_CORNER, 8)
                .putInt(PREF_ROW_GAP, 4)
                .putInt(PREF_COL_GAP, 4)
                .putInt(PREF_SIDE_MARGIN, 0)
                .remove("hint_off_up_x").remove("hint_off_up_y")
                .remove("hint_off_down_x").remove("hint_off_down_y")
                .remove("hint_off_left_x").remove("hint_off_left_y")
                .remove("hint_off_right_x").remove("hint_off_right_y")
                .remove("hint_off_press_x").remove("hint_off_press_y")
                .apply()
        }
        bumpLayoutRev()
    }

    // ── 布局热重载版本号（轮19.54）──
    // 键盘编辑器「保存」后，键盘界面必须**重新读取布局**才会生效（原来只更新内存/文件，
    // UI 没有任何东西触发重读 ⇒ 用户看到"保存后新符号没用上"）。
    // 这里用 Compose 可观察的状态：编辑器保存 → ++ → 正在显示的键盘自动重组 ✓

    private val layoutRevHolder = androidx.compose.runtime.mutableIntStateOf(0)

    /** 当前布局版本号（Compose 可观察）——键盘界面读它会自动重组。 */
    fun layoutRev(): Int = layoutRevHolder.intValue

    /** 布局发生变化（保存/删除/切主布局/导入）时调用，触发键盘热重载。 */
    private fun bumpLayoutRev() {
        layoutRevHolder.intValue = layoutRevHolder.intValue + 1
    }

    // ── 键面提示位置微调（轮19.53）──
    // 每个方向一对 X/Y 偏移（dp）。约定：
    //   上/下：Y = 从该侧边缘往里；X 正数向右
    //   左/右：X = 从同侧边缘往里；Y 正数向下
    //   长按符号：X = 从右边往里；Y = 从顶边往里

    // 轮19.57：坐标**已定稿**（按用户在 hint_offsets.txt 里实测调好的值写成默认），
    // 外置文件机制（hint_offsets.txt）已移除，避免以后两边不一致。
    // 语义：正值一律朝键面内侧（上/下 y = 距上/下边缘往里；左/右 x = 距左/右边缘往里，y 正数向下；
    //       长按 x = 距右边往里、y = 距顶边往里）。想微调用「恢复默认 + 参数」或直接找皓月改。

    /** 读取提示偏移（prefs 覆盖，缺省用内置默认值）。 */
    private fun hintOff(key: String, def: Int): Int = prefs.getInt("hint_off_$key", def)

    private fun hintOffX(key: String, def: Int): Int = hintOff(key, def).coerceIn(-80, 80)

    private fun hintOffY(key: String, def: Int): Int = hintOff(key, def).coerceIn(-80, 80)

    private fun setHintOffX(key: String, v: Int) {
        synchronized(lock) { prefs.edit().putInt("hint_off_$key", v.coerceIn(-80, 80)).apply() }
    }

    private fun setHintOffY(key: String, v: Int) {
        synchronized(lock) { prefs.edit().putInt("hint_off_$key", v.coerceIn(-80, 80)).apply() }
    }

    fun hintOffUpX(): Int = hintOffX("up_x", 0).coerceIn(-80, 80)
    fun hintOffUpY(): Int = hintOffY("up_y", -5)
    fun setHintOffUpX(v: Int) = synchronized(lock) { prefs.edit().putInt("hint_off_up_x", v.coerceIn(-80, 80)).apply() }
    fun setHintOffUpY(v: Int) = setHintOffY("up_y", v)

    fun hintOffDownX(): Int = hintOffX("down_x", 0).coerceIn(-80, 80)
    fun hintOffDownY(): Int = hintOffY("down_y", -5)
    fun setHintOffDownX(v: Int) = synchronized(lock) { prefs.edit().putInt("hint_off_down_x", v.coerceIn(-80, 80)).apply() }
    fun setHintOffDownY(v: Int) = setHintOffY("down_y", v)

    fun hintOffLeftX(): Int = hintOffX("left_x", 2)
    fun hintOffLeftY(): Int = hintOffY("left_y", 0).coerceIn(-80, 80)
    fun setHintOffLeftX(v: Int) = setHintOffX("left_x", v)
    fun setHintOffLeftY(v: Int) = synchronized(lock) { prefs.edit().putInt("hint_off_left_y", v.coerceIn(-80, 80)).apply() }

    fun hintOffRightX(): Int = hintOffX("right_x", 2)
    fun hintOffRightY(): Int = hintOffY("right_y", 0).coerceIn(-80, 80)
    fun setHintOffRightX(v: Int) = setHintOffX("right_x", v)
    fun setHintOffRightY(v: Int) = synchronized(lock) { prefs.edit().putInt("hint_off_right_y", v.coerceIn(-80, 80)).apply() }

    fun hintOffPressX(): Int = hintOffX("press_x", 3)
    fun hintOffPressY(): Int = hintOffY("press_y", -3)
    fun setHintOffPressX(v: Int) = setHintOffX("press_x", v)
    fun setHintOffPressY(v: Int) = setHintOffY("press_y", v)

    // ── 详细日志开关（轮19.83）──
    // 默认关：只记 错误/警告/关键事件；开启后额外记按键/候选/光标等高频埋点 ✓

    private const val PREF_VERBOSE_LOG = "verbose_log"

    fun verboseLog(): Boolean = prefs.getBoolean(PREF_VERBOSE_LOG, false)

    fun setVerboseLog(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_VERBOSE_LOG, v).apply() }
        com.azime.input.core.diag.Diag.setVerbose(v)
    }

    // ── 第二 / 第三候选键（轮19.55）──
    // 值 = 触发键的 code（字符如 "." ","；或 "shift" / "symbols"），空串 = 无（不拦截，保持现状）。
    // 命中且候选数足够时，按下该键直接上屏第 2 / 第 3 个候选。

    private const val PREF_CAND_KEY2 = "candidate_key_2"
    private const val PREF_CAND_KEY3 = "candidate_key_3"

    /**
     * 轮19.60：**候选快捷键命中判定**（UI 与 Service 共用一份逻辑）。
     * 中文标点按 ASCII 归一参与匹配（配置写 `.` 也能命中「。」）。
     * @return 命中的候选序号（2 或 3）；未命中返回 0
     */
    fun candidateShortcutIndex(code: String): Int {
        if (code.isEmpty()) return 0
        val norm = when (code) {
            "。", "．" -> "."; "，", "、" -> ","; "；" -> ";"; "：" -> ":"; "？" -> "?"; "！" -> "!"
            else -> code
        }
        val k2 = candidateKey2()
        val k3 = candidateKey3()
        return when {
            k2.isNotEmpty() && (norm == k2 || code == k2) -> 2
            k3.isNotEmpty() && (norm == k3 || code == k3) -> 3
            else -> 0
        }
    }

    fun candidateKey2(): String = prefs.getString(PREF_CAND_KEY2, ".") ?: "."

    fun setCandidateKey2(v: String) {
        synchronized(lock) { prefs.edit().putString(PREF_CAND_KEY2, v.trim()).apply() }
    }

    fun candidateKey3(): String = prefs.getString(PREF_CAND_KEY3, "symbols") ?: "symbols"

    fun setCandidateKey3(v: String) {
        synchronized(lock) { prefs.edit().putString(PREF_CAND_KEY3, v.trim()).apply() }
    }

    // ── 悬浮窗竖向反向（轮19.55）──
    // 竖向显示时可切换"正向/反向"：反向 = 第 1 个候选在最下、越靠后越靠上。

    private const val PREF_FLOAT_V_REVERSE = "float_vertical_reverse"

    fun floatVerticalReverse(): Boolean = prefs.getBoolean(PREF_FLOAT_V_REVERSE, false)

    fun setFloatVerticalReverse(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_FLOAT_V_REVERSE, v).apply() }
    }

    // ── 键盘左右边距（轮19.52）──

    private const val PREF_SIDE_MARGIN = "keyboard_side_margin_dp"

    /**
     * 键盘左右两侧与屏幕边缘的距离（dp，默认 0）。
     * 曲面屏/圆角屏可用它把键盘往中间收，避免边缘按键落在曲面上。
     */
    fun keyboardSideMarginDp(): Int = prefs.getInt(PREF_SIDE_MARGIN, 0).coerceIn(0, 48)

    fun setKeyboardSideMarginDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_SIDE_MARGIN, v.coerceIn(0, 48)).apply() }
    }

    // ── 手势提示位置（反馈轮11：四向预览与长按符号位置可调） ──

    private const val PREF_BUBBLE_X_DP = "bubble_x_dp"
    private const val PREF_BUBBLE_Y_EXTRA_DP = "bubble_y_extra_dp"
    private const val PREF_SWIPE_PREVIEW_ABOVE = "swipe_preview_above"

    /** 长按符号气泡水平偏移 dp（默认 3，0-24）。 */
    fun bubbleXDp(): Int = prefs.getInt(PREF_BUBBLE_X_DP, 3)

    fun setBubbleXDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_BUBBLE_X_DP, v.coerceIn(0, 24)).apply() }
    }

    /** 长按符号气泡垂直余量 dp（气泡上移 = 键高 + 该值，默认 15，5-40）。 */
    fun bubbleYExtraDp(): Int = prefs.getInt(PREF_BUBBLE_Y_EXTRA_DP, 15)

    fun setBubbleYExtraDp(v: Int) {
        synchronized(lock) { prefs.edit().putInt(PREF_BUBBLE_Y_EXTRA_DP, v.coerceIn(5, 40)).apply() }
    }

    /** 四向滑动预览显示位置：false = 键面中央（默认），true = 键面上方气泡。 */
    fun swipePreviewAbove(): Boolean = prefs.getBoolean(PREF_SWIPE_PREVIEW_ABOVE, false)

    fun setSwipePreviewAbove(v: Boolean) {
        synchronized(lock) { prefs.edit().putBoolean(PREF_SWIPE_PREVIEW_ABOVE, v).apply() }
    }

    /** 尺寸指纹：变化时 Service 重建键盘视图（onStartInputView 检查）。 */
    fun sizeSignature(): String =
        "${keyHeightDp()}x${barHeightDp()}x${barEnabled()}x${hintLong()}" +
            "x${hintUp()}x${hintDown()}x${hintLeft()}x${hintRight()}x${spaceLabel()}" +
            "x${spaceLabelOffsetDp()}x${sliderSymbolsRaw()}" +
            "x${fontSizeKey()}x${fontSizeBar()}x${keyCornerDp()}x${rowGapDp()}x${colGapDp()}" +
            "x${toolbarHeightDp()}x${handMode()}x${floatKeyboard()}x${clipSwipeDp()}x${autoPageByInput()}x${embedEnabled()}" +
            "x${com.azime.input.core.theme.KeyboardTheme.uiStyle()}" +
            "x${com.azime.input.core.theme.KeyboardTheme.accentPure()}" +
            "x${com.azime.input.core.theme.KeyboardTheme.customLightOn()}" +
            "x${com.azime.input.core.theme.KeyboardTheme.customDarkOn()}" +
            "x${com.azime.input.core.theme.KeyboardTheme.keyBgColor(false)}" +
            "x${com.azime.input.core.theme.KeyboardTheme.keyBgColor(true)}" +
            "x${com.azime.input.core.theme.KeyboardTheme.funcBgColor(false)}" +
            "x${com.azime.input.core.theme.KeyboardTheme.funcBgColor(true)}" +
            "x${floatKbdX()}x${floatKbdY()}" +
            "x${floatEnabled()}x${floatMode()}x${floatXDp()}x${floatYDp()}x${floatTextSp()}x${floatBgAlpha()}x${artName()}x${artDelay()}x${artTop(artName())}x${artLeft(artName())}x${studioRev()}" +
            "x${bubbleXDp()}x${bubbleYExtraDp()}" +
            "x${com.azime.input.core.theme.KeyboardTheme.mode()}" +
            "x${com.azime.input.core.font.FontManager.rev()}"

    // ── 工具栏自定义（○ 菜单键之外的可显示工具） ────────────

    /** 全部可选工具 id → 显示名（顺序即勾选顺序）。 */
    // 轮19.17：按用户要求精简到 11 项（其余功能仍在 ○ 菜单 / 设置里）
    val availableToolbarTools: List<Pair<String, String>> = listOf(
        "clipboard" to "剪贴板",
        "schema" to "方案",
        "numpad" to "数字",
        "emoji" to "emoji",
        "symbols" to "符号",
        "settings" to "设置",
        "voice" to "语音",
        "handwriting" to "手写",   // 轮19.116：点击打开手写板 ✓
        "ai" to "AI",              // 轮19.208：候选栏 AI 启动键（弹功能菜单 ✓）
        "hide" to "收起",
        "ascii" to "中英",
        "undo" to "撤回",
        "redo" to "重做",
        // 轮19.19
        "onehand" to "单手",
        // 轮19.67：**悬浮模式已下线**（用户要求去除；键面/工具栏都不再提供入口）
    )

    /** 工具栏两侧空间有限：最多可选 6 个（每侧 3 个）。 */
    const val MAX_TOOLBAR_TOOLS = 6

    /** 轮19.11：默认**不显示任何工具**（工具栏只有 ○ 圆环），由用户自行定制。 */
    private val defaultToolbarItems = emptyList<String>()

    /** 旧版默认集（用于识别「没定制过」的旧存档 → 视为空）。 */
    private const val LEGACY_DEFAULT_TOOLBAR = "clipboard,schema,numpad,emoji,symbols"

    fun toolbarItems(): List<String> {
        val raw = prefs.getString(PREF_TOOLBAR_ITEMS, null) ?: return defaultToolbarItems
        // 旧默认存档视为未定制（轮19.11 起默认为空）
        if (raw == LEGACY_DEFAULT_TOOLBAR) return defaultToolbarItems
        val valid = availableToolbarTools.map { it.first }.toSet()
        return raw.split(',').filter { it in valid }.take(MAX_TOOLBAR_TOOLS)
    }

    fun setToolbarItems(ids: List<String>) {
        synchronized(lock) {
            prefs.edit().putString(PREF_TOOLBAR_ITEMS, ids.joinToString(",")).apply()
        }
    }

    private fun builtinByName(name: String): KeyboardLayout? = when (name) {
        KeyboardPages.qwerty.name -> KeyboardPages.qwerty
        KeyboardPages.t9.name -> KeyboardPages.t9
        KeyboardPages.key14.name -> KeyboardPages.key14
        KeyboardPages.symbols.name -> KeyboardPages.symbols
        KeyboardPages.numpad.name -> KeyboardPages.numpad
        else -> null
    }

    /** 全部内置布局名（供键盘编辑器的"布局"列表展示）。
     * 轮19.157：顺序 = 主键盘（26键 / 九宫格 / 十四键）+ 专用页（符号 / 数字）✓ */
    fun builtinLayoutNames(): List<String> = listOf(
        KeyboardPages.qwerty.name,
        KeyboardPages.t9.name,
        KeyboardPages.key14.name,
        KeyboardPages.symbols.name,
        KeyboardPages.numpad.name,
    )

    /** 轮19.157：内置布局的显示名（编辑器 / ○ 菜单用 ✓） */
    fun builtinDisplayName(name: String): String = when (name) {
        KeyboardPages.qwerty.name -> "26键"
        KeyboardPages.t9.name -> "九宫格"
        KeyboardPages.key14.name -> "十四键"
        KeyboardPages.symbols.name -> "符号页"
        KeyboardPages.numpad.name -> "数字页"
        else -> name
    }

    /** 轮19.157：主键盘内置布局（编辑器「主键盘」方块 / 默认主键盘下拉 / ○ 菜单切换 ✓） */
    fun mainBuiltinNames(): List<String> = listOf(
        KeyboardPages.qwerty.name,
        KeyboardPages.t9.name,
        KeyboardPages.key14.name,
    )

    // ── 自定义布局 CRUD（供设置页 / 键盘编辑器调用） ──────────

    /** 已保存的自定义布局名（按保存顺序）。 */
    fun customLayoutNames(): List<String> = synchronized(lock) { customs.keys.toList() }

    fun loadLayout(name: String): KeyboardLayout? = synchronized(lock) {
        customs[name] ?: builtinByName(name)
    }

    /** 保存/覆盖一个自定义布局，并写入 JSON。 */
    fun saveLayout(layout: KeyboardLayout) {
        require(layout.name.isNotBlank()) { "布局名不能为空" }
        require(namePattern.matches(layout.name)) { "布局名仅允许字母、数字、下划线、连字符" }
        synchronized(lock) {
            customs[layout.name] = layout
            layoutFile(layout.name).writeText(gson.toJson(layout))
        }
        bumpLayoutRev()   // 轮19.54：保存即热重载
    }

    /** 删除自定义布局；若它正被使用，主键盘指针回退到内置 qwerty。 */
    fun deleteLayout(name: String) {
        synchronized(lock) {
            customs.remove(name)
            layoutFile(name).delete()
            if (activeMain == name) setActiveMainLocked(DEFAULT_MAIN)
        }
        bumpLayoutRev()   // 轮19.54：删除即热重载
    }

    /** 切换主键盘布局（接受内置名或自定义名）。 */
    fun setActiveMain(name: String) {
        synchronized(lock) { setActiveMainLocked(name) }
    }

    fun activeMainName(): String = activeMain

    /** 导出内置布局为可编辑副本（键盘编辑器「从内置复制」入口用）。 */
    fun copyOfBuiltin(name: String, newName: String): KeyboardLayout? {
        val src = builtinByName(name) ?: return null
        require(namePattern.matches(newName)) { "布局名仅允许字母、数字、下划线、连字符" }
        return src.copy(name = newName)
    }

    private fun setActiveMainLocked(name: String) {
        if (name in ReservedPageNames) return
        activeMain = name
        prefs.edit().putString(PREF_ACTIVE_MAIN, name).apply()
        bumpLayoutRev()   // 轮19.54：切主布局即热重载
    }

    fun isWorkshop() = (activeMain.startsWith("AI26_") || activeMain.startsWith("AIKeys_")) && prefs.contains("base_$activeMain")
    fun workshopColors(name:String):Map<String,String> = (prefs.getStringSet("ws_palette_$name",null) ?: setOf("key","function","accent")).mapNotNull { k->
        prefs.getString("ws_${name}_$k",null)?.let { k to it }
    }.toMap()
    fun restoreWorkshop() = synchronized(lock) {
        val old=prefs.getString("base_$activeMain",null) ?: error("没有上一个布局")
        require(loadLayout(old)!=null){"原布局已移除"}
        prefs.getString("before_$activeMain",null)?.let { raw->val e=prefs.edit(); Options.restore(e,raw);e.apply();preferredPage=prefs.getString(PREF_PREFERRED_PAGE,DEFAULT_PAGE)?:DEFAULT_PAGE }
        setActiveMainLocked(old)
    }
    internal fun installWorkshop(base:KeyboardLayout,d:com.azime.input.core.workshop.Draft) = synchronized(lock) {
        require(mainLayout()==base && activeMain==base.name){"原布局已变化，请重新进入"}
        val name="AIKeys_"+System.currentTimeMillis()
        val file=layoutFile(name);require(!file.exists() && name !in customs)
        val saved=d.layout.copy(name=name);val tmp=File(dir,"$name.tmp")
        try {
            tmp.writeText(gson.toJson(saved))
            require(gson.fromJson(tmp.readText(),KeyboardLayout::class.java)==saved){"布局校验失败"}
            check(tmp.renameTo(file)){"无法保存布局"}
        } finally {tmp.delete()}
        val edit=prefs.edit().putString("base_$name",base.name).putString("before_$name",Options.snapshot(prefs)).putStringSet("ws_palette_$name",d.colors.keys.toSet())
        Options.write(edit,d.options)
        d.colors.forEach{(k,v)->edit.putString("ws_${name}_$k",v)}
        edit.putString(PREF_ACTIVE_MAIN,name)
        check(edit.commit()) { "保存失败，请检查剩余空间" }
        preferredPage=prefs.getString(PREF_PREFERRED_PAGE,DEFAULT_PAGE)?:DEFAULT_PAGE
        customs[name]=saved;activeMain=name;bumpLayoutRev()
    }
    private fun checkpoint(c:Context)=android.util.AtomicFile(File(c.noBackupFilesDir,"workshop-checkpoint.json"))
    fun checkpointTime(c:Context)=checkpoint(c).baseFile.lastModified()
    fun checkpointSave(c:Context)=synchronized(lock){
        val l=mainLayout();require(l.name==activeMain && namePattern.matches(l.name))
        val j=org.json.JSONObject().put("layout",gson.toJson(l)).put("keyboard",Options.snapshot(prefs))
            .put("colors",org.json.JSONObject(workshopColors(l.name))).put("ai",isWorkshop())
        val f=checkpoint(c);val out=f.startWrite()
        try{out.write(j.toString().toByteArray());f.finishWrite(out)}catch(e:Exception){f.failWrite(out);throw e}
        check(f.readFully().contentEquals(j.toString().toByteArray())){"还原点校验失败"}
    }
    fun checkpointRestore(c:Context)=synchronized(lock){
        val j=org.json.JSONObject(String(checkpoint(c).readFully(),Charsets.UTF_8))
        val l=gson.fromJson(j.getString("layout"),KeyboardLayout::class.java)
        require(namePattern.matches(l.name) && l.name !in ReservedPageNames && l.rows.isNotEmpty())
        val e=prefs.edit();Options.restore(e,j.getString("keyboard"))
        val col=j.getJSONObject("colors");val fields=col.keys().asSequence().toSet()
        val existing=loadLayout(l.name)
        val copy=existing!=l && l.name !in mainBuiltinNames().filter{it!="qwerty"}
        val name=if(copy) "AI26_restore_"+System.currentTimeMillis() else l.name
        if(copy){
            val fresh=l.copy(name=name);val dest=layoutFile(name);require(!dest.exists())
            val file=android.util.AtomicFile(dest);val out=file.startWrite()
            try{out.write(gson.toJson(fresh).toByteArray());file.finishWrite(out)}catch(ex:Exception){file.failWrite(out);throw ex}
            check(gson.fromJson(dest.readText(),KeyboardLayout::class.java)==fresh)
            customs[name]=fresh;e.putString("base_$name",l.name)
        }
        if(j.getBoolean("ai") && !copy && !prefs.contains("base_$name")) e.putString("base_$name",DEFAULT_MAIN)
        for(k in fields){val color=col.getString(k);require(color.matches(Regex("#[0-9a-fA-F]{6}")));e.putString("ws_${name}_$k",color)}
        check(e.putStringSet("ws_palette_$name",fields).putString(PREF_ACTIVE_MAIN,name).commit())
        preferredPage=prefs.getString(PREF_PREFERRED_PAGE,DEFAULT_PAGE)?:DEFAULT_PAGE
        activeMain=name;bumpLayoutRev()
    }
    private fun layoutFile(name: String) = File(dir, "$name.json")
}
