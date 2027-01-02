package com.azime.input.ime
import com.azime.input.core.diag.Perf
import com.azime.input.ui.keyboard.FloatArt

import androidx.compose.ui.graphics.toArgb
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.azime.input.core.keyboard.KeyboardManager
import com.azime.input.core.action.ActionResolver
import com.azime.input.core.action.ResolvedAction
import com.azime.input.core.rime.RimeManager
import com.azime.input.core.rime.RimeManager.KEY_BACKSPACE
import com.azime.input.core.rime.RimeManager.KEY_RETURN
import com.azime.input.core.rime.RimeManager.KEY_SPACE
import com.azime.input.core.rime.toCandidate
import com.azime.input.core.speech.SpeechEngineManager
import com.azime.input.ui.editor.KeyboardEditorActivity
import com.azime.input.ui.keyboard.AzimeKeyboardScreen
import com.azime.input.ui.keyboard.LocalRingChord
import com.azime.input.ui.keyboard.RingChord
import com.azime.input.ui.keyboard.KeyAction
import com.azime.input.ui.keyboard.KeyboardUiState
import com.azime.input.ui.settings.SettingsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

class AZimeService : InputMethodService() {

    private val lifecycleOwner = ImeLifecycleOwner()
    /**
     * 轮19.24（打字手感）：引擎调用**单线程串行**执行。
     * 原来用 `Dispatchers.Default`（多线程池）→ 每次按键各起一个协程并发打 librime，
     * 而 librime 内部有全局锁，多线程只会互相等待、还可能出现处理顺序错乱 ⇒ 快速打字时
     * 表现为"粘滞、跟不上手速"。单线程（FIFO）与 trime2 的 RimeDispatcher 同思路。
     */
    private val engineDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + engineDispatcher)
    private val uiState = MutableStateFlow(KeyboardUiState())



    /** 语音输入 RMS（dB）：高频回调独立 State，只供声纹 Canvas 读取，不走 uiState 重组链。 */
    private val voiceRmsState = androidx.compose.runtime.mutableStateOf(0f)

    /**
     * 撤回栈（轮19.1）：记录**操作**而非仅上屏文本——修复退格下滑「撤回」失效：
     * - INSERT：上屏过文本 → 撤回时删除该段（撤销上屏）
     * - DELETE：删除过文本 → 撤回时重新插入（恢复删除，这才是「撤回」的预期语义）
     * 此前只记上屏文本且撤回总是删除，导致「上滑全删 → 下滑撤回」把无关文本又删一遍。
     */
    private class UndoOp(val text: String, val isDelete: Boolean)
    private val undoStack = ArrayDeque<UndoOp>()
    /** 轮19.17：redo 栈（撤回过的操作可重做；任何新操作都会清空它）。 */
    private val redoStack = ArrayDeque<UndoOp>()

    /** 退格左滑选择态（trime2 退格脚本锚点模型）：锚点与选区活动端（UTF-16 坐标）。 */
    private var selectAnchor = -1
    private var selectCursor = -1

    /** 摇杆「快捷指针」选区锚点（-1 表示未开始）。 */
    private var joystickAnchor = -1
    private var selectionEnd = -1
    private var selectionGesture = 0L

    // ── 剪贴板历史 / 收藏（jqb.lua 风格，持久化 clipboard.json / phrase.json） ──
    private val clipHistory = mutableListOf<String>()
    private val phraseItems = mutableListOf<String>()
    private val clipHistoryFile by lazy { File(filesDir, "clipboard.json") }
    private val phraseFile by lazy { File(filesDir, "phrase.json") }

    /** 键盘尺寸签名：变化时在 onStartInputView 重建视图（高度滑杆热生效）。 */
    private var lastSizeSignature: String = ""

    /** 轮19.7：方案列表是否需要重新拉取（部署/切组/引擎就绪后置 true）。 */
    @Volatile private var schemasDirty = true

    /**
     * 轮19.16：被「按键消亡」过的复制条文本。
     * 真因——原来消亡只是把 clipText 清空，而 readClipboard() 只跳过 `lastCommittedClip`
     * （那条只在**点击复制条上屏**时才写），于是任何再次触发的 readClipboard
     * （剪贴板监听器重放 / 重新弹出键盘）都会把文本重新塞回去 ⇒ 表现为
     * 「打字怎么都不消失，只有点一下上屏才消失」。现在消亡时记住文本，同文本不再复活。
     */
    @Volatile private var dismissedClip: String = ""

    private val clipboardManager by lazy {
        getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }

    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        // 轮19.28：这是**用户真的复制了一次** → 必须显示（不受"已上屏/已消亡"抑制）
        readClipboard(fromUserCopy = true)
    }

    override fun onCreate() {
        instance = this
        super.onCreate()
        lifecycleOwner.onCreate()
        com.azime.input.core.diag.Diag.info("IME", "onCreate (service started)")
        // 轮19.99：给「打字振动 → 系统键盘触感」模式提供宿主 View（IME 窗口的 decorView ✓）
        com.azime.input.core.haptic.HapticsManager.hostViewProvider = {
            runCatching { window?.window?.decorView }.getOrNull()
        }
        // 沉浸式圆角：IME 窗口透明，键盘顶部圆角下透出应用内容；
        // 底部导航条增高区涂键盘背景色（随深浅色主题），实现底部沉浸
        runCatching {
            window.window?.let { w ->
                w.setBackgroundDrawableResource(android.R.color.transparent)
                w.navigationBarColor = navBarColorInt()
                w.isNavigationBarContrastEnforced = false
                // 轮19.20：悬浮模式 → IME 窗口铺满整屏（否则键盘往上拖会被窗口裁掉/被 App 挡住），
                // 具体可触摸范围由 onComputeInsets 的 touchableRegion 限定为键盘矩形，其余穿透给 App。
                if (KeyboardManager.floatKeyboard()) {
                    w.setLayout(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    w.setDimAmount(0f)
                }
            }
        }
        // AZimeApplication already loaded layouts; do not read them twice.
        clipHistory.addAll(loadJsonList(clipHistoryFile))
        phraseItems.addAll(loadJsonList(phraseFile))
        // 轮19.1 修复：加载的剪贴板历史必须推给 uiState，否则要等下一次复制（recordClip）
        // 才会出现在面板里——表现为「更新后要复制一段内容，原有内容才显示」。
        uiState.update {
            it.copy(
                clipHistory = clipHistory.toList(),
                phraseItems = phraseItems.toList(),
            )
        }
        if (KeyboardManager.clipStripEnabled()) {
            clipboardManager.addPrimaryClipChangedListener(clipboardListener)
        }
        // 轮19.17（省电 P0）：**引擎懒初始化**——onCreate 不再加载 librime/建会话。
        // 依据：手机侧报告显示系统在熄屏期会反复重绑 IME（launches: 4），
        // 每次重绑都在这里做「加载词典 + 建会话」的重活，形成熄屏 CPU（4.55 mAh）。
        // 现在推迟到第一次 onStartInputView（键盘真要显示时）；屏幕解锁时**预热**补回首弹延迟。
        registerUnlockPrewarm()
    }

    /** 屏幕解锁后预热引擎（把懒初始化的首弹延迟补回来）。 */
    private fun registerUnlockPrewarm() {
        runCatching {
            val filter = android.content.IntentFilter(android.content.Intent.ACTION_USER_PRESENT)
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
                        ensureEngineAsync()
                    }
                },
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    @Volatile private var engineInitStarted = false

    /** 懒初始化入口（可重复调用，内部只跑一次）。 */
    private fun ensureEngineAsync() {
        if (engineInitStarted) return
        engineInitStarted = true
        scope.launch {
            val ok = RimeManager.ensureReady(applicationContext)
            val sessionOk = ok && RimeManager.ensureSession()
            schemasDirty = true
            uiState.update {
                it.copy(
                    ready = sessionOk,
                    schemaName = if (sessionOk) RimeManager.currentSchema() else "",
                    // 轮19.105：引擎初始化失败不再写 statusMessage（那个字段只在方案组面板里才可见 ✗）⇒ 走日志 ✓
                )
            }
            refreshState()
            // 首次部署可能超过会话等待窗口（大词典编译）：有上限的退避重试
            //（轮19.7：无上限 3s 轮询会在引擎起不来时永久唤醒，已改上限 20 次 ≈ 4 分钟）
            var attempt = 0
            while (!RimeManager.isSessionReady() && attempt < 20) {
                kotlinx.coroutines.delay(if (attempt < 5) 3000L else 15_000L)
                attempt++
                if (RimeManager.ensureSessionNow()) {
                    schemasDirty = true
                    refreshState()
                    break
                }
            }
        }
    }

    /** 轮19.21：按当前模式应用 IME 窗口布局（悬浮 → 铺满整屏；普通 → 由内容决定高度）。 */
    private fun applyKeyboardWindowLayout() {
        val w = window.window ?: return
        if (KeyboardManager.floatKeyboard()) {
            w.setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            )
            w.setDimAmount(0f)
        } else {
            w.setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /**
     * 轮19.20：悬浮模式下把窗口的可触摸区域限定为键盘矩形，其余触摸穿透给下面的 App；
     * contentTopInsets 报满屏（不让 App 为悬浮键盘让位，键盘浮在上层）。
     */
    override fun onComputeInsets(outInsets: android.inputmethodservice.InputMethodService.Insets?) {
        super.onComputeInsets(outInsets)
        if (outInsets == null) return
        if (!KeyboardManager.floatKeyboard()) return
        val top = KeyboardManager.floatKbdTop
        val bottom = KeyboardManager.floatKbdBottom
        val hm = resources.displayMetrics
        // 轮19.22：**关键**——contentTopInsets 报满屏高度，App 不会被键盘顶起/压扁，
        // 而是整屏铺开、键盘浮在它之上（19.20/19.21 只设了 touchableRegion，App 仍被让位）
        outInsets.contentTopInsets = hm.heightPixels
        outInsets.visibleTopInsets = hm.heightPixels
        if (top < 0 || bottom <= top) return
        outInsets.touchableInsets = android.inputmethodservice.InputMethodService.Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(0, top, hm.widthPixels, bottom)
    }

    override fun onCreateInputView(): View {
        traceIme("createView")
        lifecycleOwner.resume() // 视图可能被重建（配置变化），确保 Compose 生命周期就绪
        val composeView = ComposeView(this)
        keyboardView=composeView
        composeView.setViewTreeLifecycleOwner(lifecycleOwner)
        composeView.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
        // 不能预先 setContent：ComposeView.onAttachedToWindow 会立刻创建组合，
        // 而 WindowRecomposer 从窗口「根视图」查找 ViewTreeLifecycleOwner，此时祖先链
        // 还没挂 owner，会抛 "ViewTreeLifecycleOwner not found from ...parentPanel" 并崩溃。
        // 所以 attach 后先补挂整条祖先链，随后立即设内容，避免首帧测量空视图。
        composeView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                var p = v.parent as? View
                while (p != null) {
                    p.setViewTreeLifecycleOwner(lifecycleOwner)
                    p.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
                    p = p.parent as? View
                }
                if (!composeView.hasComposition) {
                    composeView.setContent {
                        MaterialTheme(colorScheme = lightColorScheme()) {
                            val state by uiState.collectAsState()
                            val chord=androidx.compose.runtime.remember(FloatArt.session){RingChord()}
                            androidx.compose.runtime.CompositionLocalProvider(LocalRingChord provides chord) {
                                AzimeKeyboardScreen(state = state, onAction = ::onKeyAction, voiceRms = voiceRmsState)
                            }
                        }
                    }
                }
            }

            override fun onViewDetachedFromWindow(v: View) {}
        })
        return composeView
    }

    private var keyboardView:ComposeView?=null
    private var showSerial=0L
    private var cursorSubscribed=false
    private var deferred=false
    private fun traceIme(event:String){
        val now=System.currentTimeMillis()
        val serial=showSerial
        scope.launch(Dispatchers.IO){
            runCatching { synchronized(Perf){
                val folder=com.azime.input.core.diag.Diag.dir() ?: return@synchronized
                val f=File(folder,"ime-open.txt")
                if(f.length()>131072)f.delete()
                f.appendText("$now #$serial $event\n")
            } }
        }
    }
    override fun onShowInputRequested(flags:Int,configChange:Boolean):Boolean {
        val ok=super.onShowInputRequested(flags,configChange)
        traceIme("requested flags=$flags config=$configChange allowed=$ok")
        return ok
    }
    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        traceIme("startInput restart=$restarting")
        if (!restarting) FloatArt.reset()
        super.onStartInput(info, restarting)
        invalidateAi()
        // AI 会话是单编辑器临时态，切换宿主输入框必须重置，避免旧缓冲写进新输入框。
        if (com.azime.input.core.ai.AiSession.isActive()) com.azime.input.core.ai.AiSession.turnOff()
        // 轮19.38：同一窗口内切换输入框（密码框 → 普通框）时 onStartInputView 不一定重跑，
        // 这里补一次，保证中英/页面能跟着输入框类型恢复。
        if (!restarting) runCatching { applyAutoPageForEditor(info) }
    }

    private var drawStart = 0L
    private var opening = 0L
    private var measuredView: View? = null
    private val drawObserver = android.view.ViewTreeObserver.OnPreDrawListener {
        if (opening != 0L || drawStart != 0L) {
            val now = System.nanoTime()
            if (opening != 0L) {
                val view=keyboardView
                if(view!=null && view.isAttachedToWindow && view.height>0 && view.width>0 && view.hasComposition){
                    Perf.open.add((now-opening)/1000)
                    traceIme("preDraw us=${(now-opening)/1000} h=${view.height}")
                    opening=0L
                    if(deferred){
                        deferred=false
                        val serial=showSerial
                        view.post {
                            if(serial==showSerial && measuredView!=null && view.isAttachedToWindow){
                                if(KeyboardManager.floatEnabled()) cursorSubscribed=runCatching{currentInputConnection?.requestCursorUpdates(android.view.inputmethod.InputConnection.CURSOR_UPDATE_MONITOR)==true}.getOrDefault(false)
                                readClipboard()
                            }
                        }
                    }
                }
            }
            if (drawStart != 0L) Perf.nextDraw.add((now - drawStart) / 1000)
            drawStart = 0L
        }
        true
    }
    private fun stopMeasurement() {
        measuredView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(drawObserver)
        measuredView = null
        opening = 0L
        drawStart = 0L
        Perf.hide()
    }
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        val startNs = System.nanoTime()
        showSerial++
        traceIme("startView restart=$restarting")
        super.onStartInputView(info, restarting)
        FloatArt.visible = true
        deferred=true
        opening=startNs
        if (measuredView == null) {
            measuredView = window?.window?.decorView
            measuredView?.viewTreeObserver?.addOnPreDrawListener(drawObserver)
            Perf.show(scope)
        }
        keyboardView?.invalidate()
        lifecycleOwner.resume()
        currentEditorInfo = info
        // 主题深浅色可能已切换：每次弹键刷新导航条增高区颜色
        applyWindowBarColors()
        // 轮19.30：按输入框类型自动切页 / 切中英（登录账号常见场景）
        applyAutoPageForEditor(info)
        selectAnchor = -1
        selectCursor = -1
        joystickAnchor = -1
        // 键盘高度/增高行设置变化后热重建视图
        val sig = KeyboardManager.sizeSignature()
        if (lastSizeSignature.isNotEmpty() && sig != lastSizeSignature) {
            setInputView(onCreateInputView())
        }
        lastSizeSignature = sig
        // 轮19.17：真正的引擎初始化推迟到这里（键盘第一次要显示时）
        ensureEngineAsync()
        val serial=showSerial
        window?.window?.decorView?.postDelayed({
            if(serial==showSerial && opening!=0L && measuredView!=null){
                val v=keyboardView
                traceIme("late ms=${(System.nanoTime()-startNs)/1000000} attached=${v?.isAttachedToWindow} h=${v?.height} shown=$isInputViewShown")
                if(isInputViewShown && v?.isAttachedToWindow==true){v.requestLayout();v.invalidate()}
            }
        },450L)
        scope.launch { refreshState() }
    }

    /** 轮19.11：系统回传光标位置 → 存进 uiState 供悬浮窗定位；同时把光标附近的文本告诉引擎。 */
    override fun onUpdateCursorAnchorInfo(info: android.view.inputmethod.CursorAnchorInfo?) {
        super.onUpdateCursorAnchorInfo(info)
        if (info == null) return
        val matrix = info.matrix
        val rect = android.graphics.RectF()
        var ok = false

        // ① 优先「字符外框」。下标未知时（很多自定义输入框不给 insertionIndex）**扫描全部可用外框**，
        //    取最后一个有效值 —— 光标通常在已输入内容末尾，这个近似比"没有"好得多。
        runCatching {
            val count = (info.javaClass.getMethod("getCharacterBoundsCount").invoke(info) as? Int) ?: 0
            val idx = (info.javaClass.getMethod("getInsertionIndex").invoke(info) as? Int) ?: -1
            val order: List<Int> = if (idx in 0 until count) listOf(idx, idx - 1)
            else (count - 1 downTo 0).toList()
            for (k in order) {
                if (k < 0 || k >= count) continue
                val cb = info.getCharacterBounds(k) ?: continue
                if (cb.height() > 0f && !cb.left.isNaN() && !cb.right.isNaN() &&
                    !cb.top.isNaN() && !cb.bottom.isNaN()
                ) {
                    rect.set(cb)
                    ok = true
                    com.azime.input.core.diag.Diag.log(
                        "CursorAnchor", "charBounds k=$k count=$count idx=$idx rect=${cb.left},${cb.top},${cb.right},${cb.bottom}",
                    )
                    break
                }
            }
        }

        // ② 退回插入点标记。**必须过滤 NaN/Infinity/零高度** ——
        //    闲鱼给的就是 NaN（只判 Float.MAX_VALUE 会放行 ⇒ NaN.toInt()=0 ⇒ 浮窗退化成固定位置）
        if (!ok) runCatching {
            val h = info.insertionMarkerHorizontal
            val t = info.insertionMarkerTop
            val b = info.insertionMarkerBottom
            val sane = !h.isNaN() && !t.isNaN() && !b.isNaN() &&
                !h.isInfinite() && !t.isInfinite() && !b.isInfinite() &&
                t != Float.MAX_VALUE && b > t
            if (sane) {
                rect.set(h, t, h + 1f, b)
                ok = true
                com.azime.input.core.diag.Diag.log("CursorAnchor", "insertionMarker h=$h top=$t bottom=$b")
            }
        }

        // ③ 都没拿到 ⇒ 保持上一次位置（不要清零）
        if (!ok) {
            com.azime.input.core.diag.Diag.log("CursorAnchor", "no-bounds(keep-last)")
            return
        }
        matrix.mapRect(rect)
        val cl = rect.left
        val cb2 = rect.bottom
        if (cl.isNaN() || cb2.isNaN() || cb2 <= 0f) {
            com.azime.input.core.diag.Diag.log("CursorAnchor", "bad-after-matrix(keep-last)")
            return
        }
        uiState.update { it.copy(cursorLeft = cl.toInt(), cursorBottom = cb2.toInt()) }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        traceIme("finishView pending=${opening!=0L}")
        stopMeasurement()
        // 轮19.76：**这里不能收浮窗** —— 不少 App 在组合变化/自绘输入框刷新时会反复触发
        // onFinishInputView ⇒ 打两个字母浮窗就被关掉（用户实测"打两个字母就消失"）✗
        // 正确的收网时机是窗口真正隐藏（onWindowHidden）或服务销毁（onDestroy）✓
        lifecycleOwner.pause()
        // 键盘收起时若在听写中，取消识别
        if (uiState.value.voiceState == "listening") {
            SpeechEngineManager.cancel()
            voiceRmsState.value = 0f
            uiState.update { it.copy(voiceState = "idle") }
            clearVoiceComposing()   // 轮19.105：清掉语音预览 ✓
        }
        // 轮19.9（对齐 Xime clearInputState）：收起键盘即关闭残留面板——
        // 既避免下次弹出时渲染上一次的面板背景，也让面板持有的列表/图标引用可被回收。
        uiState.update {
            it.copy(
                showClipboardPanel = false,
                showMenuPanel = false,
                showCandidatePanel = false,
                showSchemaPanel = false,
            )
        }
        // 轮19.11：停止光标监听 + 清掉光标坐标
        if(cursorSubscribed) runCatching {currentInputConnection?.requestCursorUpdates(0)}
        cursorSubscribed=false
        uiState.update { it.copy(cursorLeft = -1, cursorBottom = -1) }
        // 语音 = 最重的可选资源：闲置后卸载（90s 宽限）
        scheduleSpeechEngineRelease()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        traceIme("hidden")
        FloatArt.reset()
        super.onWindowHidden()
    }
    override fun onWindowShown() {
        traceIme("shown")
        super.onWindowShown()
        FloatArt.visible = true
    }
    override fun onFinishInput() {
        FloatArt.reset()
        invalidateAi()
        RimeManager.clearComposition()
        scope.launch { refreshState() }
        super.onFinishInput()
    }

    override fun onDestroy() {
        FloatArt.reset()
        stopMeasurement()
        invalidateAi()
        instance = null
        com.azime.input.core.diag.Diag.info("IME", "onDestroy (service stopped)")
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipboardListener) }
        SpeechEngineManager.cancel()
        // 轮19.9（省电，对齐 trime2 / Xime 的退出释放）：服务真的被系统销毁时，
        // 主动释放 librime 引擎与语音 ONNX 会话，避免 native 内存长期驻留。
        speechReleaseJob?.cancel()
        runCatching { RimeManager.releaseAll() }
        runCatching { SpeechEngineManager.releaseEngines() }
        scope.cancel()
        lifecycleOwner.destroy()
        super.onDestroy()
    }

    /** 轮19.9：语音引擎延迟释放任务（键盘收起后开始计时，期间再次听写会取消）。 */
    private var speechReleaseJob: kotlinx.coroutines.Job? = null

    /**
     * 语音引擎「用完即卸」——Xime 是键盘收起立即 release（见其 onFinishInputView），
     * trime2 是 onWindowHidden 销毁 Speech。这里给 90s 宽限：连续听写不会反复加载模型，
     * 真正闲置后再卸载，省掉 ONNX 会话常驻的内存与后台开销。
     */
    private fun scheduleSpeechEngineRelease(delayMs: Long = 90_000L) {
        speechReleaseJob?.cancel()
        speechReleaseJob = scope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (uiState.value.voiceState != "listening") {
                runCatching { SpeechEngineManager.releaseEngines() }
            }
        }
    }

    // ── 语音输入（轮19：本地模型 / 联网 API，系统 SpeechRecognizer 已删除） ──

    /** 当前选中引擎（speech_prefs；与设置页共用 key）。 */
    private fun currentSpeechEngine(): String =
        getSharedPreferences("speech_prefs", Context.MODE_PRIVATE)
            .getString("engine", SpeechEngineManager.ENGINE_SENSE_VOICE)
            ?: SpeechEngineManager.ENGINE_SENSE_VOICE

    private fun handleVoiceToggle() {
        // 轮19.9：本次要用语音，取消「闲置卸载」计时，避免引擎刚加载又被回收
        speechReleaseJob?.cancel()
        if (uiState.value.voiceState == "listening") {
            // 点击结束：停止录音，sense_voice/web_api 在 stop 后解码上屏
            SpeechEngineManager.stop()
            return
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            // IME 无法弹权限对话框：跳设置页授权（语音输入大项里有申请按钮）
            // 轮19.105：同样改为可见提示 ✓
            toast("语音输入需要麦克风权限，请在设置中开启")
            onKeyAction(KeyAction.OpenSettings)
            return
        }
        val engine = currentSpeechEngine()
        // 轮19.189：入口埋点 ✓（之前"点了没反应"完全无日志 ✗ 无法定位 ✓）
        val cfgNow = if (engine == SpeechEngineManager.ENGINE_WEB_API) SpeechEngineManager.webApiConfig(this) else null
        com.azime.input.core.diag.Diag.log(
            "Speech",
            "语音按钮 engine=$engine provider=${com.azime.input.core.speech.WebAsrProviders.activeId(this)} " +
                "cfg=${cfgNow?.let { "proto=${it.protocol} model=${it.model} url=${it.baseUrl.take(60)}" } ?: "null"}",
        )
        // 引擎就绪检查（web_api 只查配置完整，网络可达性由请求时反馈）
        val ready = if (engine == SpeechEngineManager.ENGINE_WEB_API) {
            cfgNow != null
        } else {
            SpeechEngineManager.isEngineReady(engine)
        }
        if (!ready) {
            val hint = when (engine) {
                SpeechEngineManager.ENGINE_SENSE_VOICE ->
                    "SenseVoice 模型未就绪：将模型文件放入 Documents/Oime/models/sense-voice/"
                SpeechEngineManager.ENGINE_ZIPFORMER ->
                    "zipformer 模型未就绪：将模型文件放入 Documents/Oime/models/zipformer/"
                else -> "联网 API 未配置：设置 → 语音输入 → 联网 API"
            }
            com.azime.input.core.diag.Diag.warn("Speech", "语音未就绪（engine=$engine）：$hint")
            uiState.update { it.copy(statusMessage = hint) }
            return
        }
        voiceStreamed = false          // 轮19.109：开始新一轮听写，复位 ✓
        uiState.update { it.copy(voiceState = "listening", statusMessage = "") }
        SpeechEngineManager.start(
            engine = engine,
            callbacks = object : SpeechEngineManager.Callbacks {
                override fun onRms(rmsDb: Float) {
                    voiceRmsState.value = rmsDb
                }

                override fun onResult(text: String) {
                    voiceRmsState.value = 0f
                    uiState.update { it.copy(voiceState = "idle") }
                    val ic = currentInputConnection
                    // 轮19.183：**口头指令** —— 说「帮我写…/翻译…/改写…」时交给 AI 生成 ✓
                    if (ic != null && text.isNotBlank() &&
                        com.azime.input.core.ai.AiManager.isEnabled(this@AZimeService, com.azime.input.core.ai.AiManager.F_COMMAND)
                    ) {
                        val isCmd = listOf("帮我写", "写一段", "写一篇", "生成一段", "生成一篇",
                            "翻译成", "翻译为", "改写为", "改写一下", "解释一下", "总结一下")
                            .any { text.startsWith(it) }
                        if (isCmd) {
                            toast("AI 生成中…")
                            scope.launch {
                                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    com.azime.input.core.ai.AiManager.chat(
                                        this@AZimeService,
                                        com.azime.input.core.ai.AiManager.SYS_COMMAND,
                                        text, role=com.azime.input.core.ai.AiManager.F_COMMAND,
                                    )
                                }
                                if (r.ok) {
                                    runCatching { ic.finishComposingText() }
                                    commitToTarget(r.text)
                                    if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(r.text)
                                } else {
                                    toast(r.error)
                                }
                            }
                            return
                        }
                    }
                    if (ic != null && text.isNotBlank()) {
                        if (voiceStreamed) {
                            // 轮19.109：**流式过的场景** —— 预览已经在输入区里了 ⇒ 只**定稿** ✓
                            // 旧实现先 finishComposingText 再 commitText ⇒ 预览定稿后又插一遍 ✗
                            // ⇒ 一加 13 实测「语音测试」变成「语音测试语音测试」✗ 的真因 ✓
                            runCatching {
                                ic.setComposingText(text, 1)    // 用最终结果覆盖预览（可能有修正 ✓）
                                ic.finishComposingText()        // 定稿，**不** 再 commitText ✓
                            }
                        } else {
                            // 非流式（sense_voice / 联网 API）：没有预览 ⇒ 正常上屏 ✓
                            runCatching { ic.finishComposingText() }
                            commitToTarget(text)
                        }
                        if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(text)
                    }
                }

                override fun onError(message: String) {
                    voiceStreamed = false
                    voiceRmsState.value = 0f
                    uiState.update { it.copy(voiceState = "idle") }
                    clearVoiceComposing()                       // 清掉预览 ✓
                    // 轮19.105：原来写进 statusMessage ✗ —— 那个字段只在「方案组」子面板渲染 ✗
                    // ⇒ 用户根本看不到 ✗；改为 **Toast（可见）+ Diag（可查）** ✓
                    com.azime.input.core.diag.Diag.warn("Speech", "语音失败：$message")
                    toast(message)
                }

                override fun onRecordingStopped() {
                    // 轮19.191：录音结束即离开 listening ✓（后续可能在等网络结果）
                    voiceRmsState.value = 0f
                    uiState.update { it.copy(voiceState = "idle") }
                }

                override fun onPartial(text: String) {
                    // 轮19.105：★ **真正的"边说边出"** —— 增量直接写进**输入区**（composing 预览 ✓），
                    // 不再写那个看不见的 statusMessage ✗
                    // ⚠️ zipformer 的增量是**整段重写**（不是追加 ✗）⇒ 必须 setComposingText(全文,1)
                    //    做**替换** ✓，写成 append 会越说越乱 ✗
                    val ic = currentInputConnection ?: return
                    voiceStreamed = true          // 轮19.109：标记已流式预览过（结束时要定稿而非插入 ✗）
                    runCatching { ic.setComposingText(text, 1) }
                }
            },
        )
    }

    /** 轮19.109：本次语音是否已经用 composing **预览**流过字（决定结束时"定稿"还是"插入"✓）。 */
    @Volatile private var voiceStreamed = false

    // ── 语音辅助（轮19.105）─────────────────────────────────

    /** 清掉语音的 composing 预览（取消 / 失败时用 ✓）。 */
    private fun clearVoiceComposing() {
        val ic = currentInputConnection ?: return
        runCatching {
            ic.setComposingText("", 1)
            ic.finishComposingText()
        }
    }

    /** 轻提示（IME 里 statusMessage 基本看不到 ✗ ⇒ 关键信息用 Toast 才可见 ✓）。 */
    private fun toast(msg: String) {
        runCatching {
            android.os.Handler(mainLooper).post {
                android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ── 剪贴板 ───────────────────────────────────────────────

    /** 最近一次从剪贴板条/面板上屏的文本：再次读到同文本时不再显示（xime 式消亡）。 */
    @Volatile private var lastCommittedClip: String? = null

    /** 轮19.52：最近一次上屏文本（RepeatCommit 内置动作复用）。 */
    @Volatile private var lastCommittedText: String? = null

    /** 导航条增高区颜色 = 键盘背景色（深浅色感知，与 buildKeyboardColors 的 bg 保持一致）。 */
    /**
     * 轮19.27：立即重刷 IME 窗口的导航栏（系统底部条）颜色。
     * 原来只在 onStartInputView 里设过一次 → ○ 菜单切亮/暗色后，**键盘外的系统底部栏**
     * 要等重新弹键盘才变色。切换动作里调用它即可即时跟随。
     */
    private fun applyWindowBarColors() {
        runCatching {
            window.window?.let { w ->
                w.navigationBarColor = navBarColorInt()
                w.isNavigationBarContrastEnforced = false
            }
        }
    }

    /**
     * 轮19.32：导航栏（键盘下方那条系统增高区）颜色**直接取键盘底色**——
     * 这样界面风格（Material / Miuix）、亮暗、以及任何外观调整都会一起跟随，
     * 不会再出现"键盘换了皮、底部条还是旧色"的割裂感。
     */
    private fun navBarColorInt(): Int {
        val nightMask = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val dark = com.azime.input.core.theme.KeyboardTheme.isDark(
            nightMask == android.content.res.Configuration.UI_MODE_NIGHT_YES,
        )
        return com.azime.input.ui.keyboard.buildKeyboardColors(dark).bg.toArgb()
    }

    /**
     * 轮19.30：按 `EditorInfo.inputType` 自动切键盘页 ——
     * - 电话 / 纯数字 / 小数 → **九宫格数字页**（登录输账号、验证码最常见）
     * - 密码 / 邮箱 / 网址（且引擎在中文态）→ **切英文（ascii）+ 主键盘**
     * - 其它（普通文本）→ 回主键盘
     * 受设置「输入框类型自动切页」总开关控制。
     */
    /**
     * 轮19.38：记录「当前英文态是**因为输入框类型自动切过去的**」。
     * 用于回到普通文本框时恢复中文——避免与用户手动切中英打架。
     */
    @Volatile private var autoAsciiApplied = false

    private fun applyAutoPageForEditor(info: android.view.inputmethod.EditorInfo?) {
        if (info == null) return
        if (!KeyboardManager.autoPageByInput()) return
        val cls = info.inputType and android.text.InputType.TYPE_MASK_CLASS
        val variation = info.inputType and android.text.InputType.TYPE_MASK_VARIATION
        val wantAscii = when {
            cls == android.text.InputType.TYPE_CLASS_TEXT -> {
                variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            else -> false
        }
        val wantNumpad = cls == android.text.InputType.TYPE_CLASS_NUMBER ||
            cls == android.text.InputType.TYPE_CLASS_PHONE ||
            cls == android.text.InputType.TYPE_CLASS_DATETIME
        // 页面：数字类 → numpad；其余 → main
        val page = if (wantNumpad) "numpad" else "main"
        // 轮19.38（真 bug 修复）：原实现**只会把 ascii 设成 true，从不设回 false** ⇒
        // 输完密码/账号后回到普通文本框仍是英文（用户反馈）。现在：
        //   · 密码/邮箱/数字类 → 自动切英文（并记住"这是我们自动切的"）
        //   · 回到普通文本框且这个英文是自动切来的 → **恢复中文**
        //   · 用户自己手动切的英文不受影响（只恢复自动切的那一次）
        val numericLike = wantAscii || wantNumpad
        var asciiChanged = false
        if (numericLike) {
            if (!uiState.value.asciiMode) {
                RimeManager.setOption("ascii_mode", true)
                asciiChanged = true
            }
            autoAsciiApplied = true
        } else if (autoAsciiApplied) {
            if (uiState.value.asciiMode) {
                RimeManager.setOption("ascii_mode", false)
                asciiChanged = true
            }
            autoAsciiApplied = false
        }
        if (page != uiState.value.page || asciiChanged) {
            com.azime.input.core.diag.Diag.log(
                "AutoPage",
                "cls=${cls shr 24} variation=${variation shr 16} page=$page " +
                    "ascii=$wantAscii restore=${!numericLike} changed=$asciiChanged",
            )
            uiState.update { it.copy(page = page) }
        }
    }

    private fun readClipboard(fromUserCopy: Boolean = false) {
        // 轮19.17：复制条关闭时完全不读剪贴板（隐私 + 少一个回调唤醒源）
        if (!KeyboardManager.clipStripEnabled()) return
        val clip = runCatching { clipboardManager.primaryClip }.getOrNull() ?: return
        if (clip.itemCount == 0) return
        val item = clip.getItemAt(0)
        val uri: Uri? = item.uri
        if (uri != null && (uri.scheme == "content")) {
            // 图片类剪贴板：落盘保存（存图片）
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val dir = File(filesDir, "clipboard").apply { mkdirs() }
                    val target = File(dir, "clip_${System.currentTimeMillis()}")
                    contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (target.length() > 0) {
                        uiState.update {
                            it.copy(
                                clipText = "🖼 [图片 ${target.length() / 1024}KB]",
                                clipAtMs = System.currentTimeMillis(),
                                clipFull = target.absolutePath,
                            )
                        }
                    }
                }
            }
            return
        }
        val text = item.coerceToText(this)?.toString().orEmpty()
        if (text.isNotBlank()) {
            // 轮19.28：抑制规则只对"弹键盘时的复读"生效——
            // 真·复制事件（fromUserCopy）永远显示，否则「复制 A → 再复制一次」会被判定成重复而不显示
            // （用户反馈：复制一条内容后，再次复制无法显示到工具栏）。
            val key = text.take(80)
            if (!fromUserCopy) {
                if (key == lastCommittedClip) return
                if (key == dismissedClip) {
                    com.azime.input.core.diag.Diag.log("Clip", "skip re-show (dismissed)")
                    return
                }
            } else if (key == uiState.value.clipText) {
                return // 已经在显示同一条了，避免重复触发
            }
            com.azime.input.core.diag.Diag.log("Clip", "show strip: ${key.take(20)}")
            // 轮19.24：clipText 只存前 80 字用于显示；clipFull 存完整文本供上屏
            uiState.update {
                it.copy(clipText = key, clipAtMs = System.currentTimeMillis(), clipFull = text)
            }
            recordClip(text)
        }
    }

    /** 新复制文本入历史：去重后插到最前，上限 100 条（jqb 同款策略）。 */
    private fun recordClip(text: String) {
        if(clipHistory.firstOrNull()==text)return
        clipHistory.remove(text)
        clipHistory.add(0, text)
        while (clipHistory.size > 100) clipHistory.removeAt(clipHistory.size - 1)
        saveJsonList(clipHistoryFile, clipHistory)
        uiState.update { it.copy(clipHistory = clipHistory.toList()) }
    }

    private fun loadJsonList(file: File): MutableList<String> = runCatching {
        val arr = org.json.JSONArray(file.readText())
        (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun saveJsonList(file: File, list: List<String>) {
        runCatching { file.writeText(org.json.JSONArray(list).toString()) }
    }

    // ── 按键处理 ─────────────────────────────────────────────

    /**
     * 轮19.11b：按字符数移动光标（负=左）。优先 `setSelection`（用 ExtractedText 拿绝对位置），
     * 拿不到再退回 DPAD 方向键事件。
     */
    /**
     * 轮19.19：按字符数移动光标（负=左）。
     * ① `setSelection`（用 ExtractedText 取绝对位置）→ **回读校验**是否真的动了；
     * ② 没动就回落到 DPAD 方向键事件（部分 App 只认它）；
     * ③ 再不行用 `deleteSurroundingText` 无副作用探测（仅记录日志，便于真机定位）。
     * 关键：调用点必须在 commitText 的 batch 之外（batch 内 getExtractedText 是过期快照）。
     */
    /**
     * 轮19.21：**成对括号自动居中**——上屏「（）」这类成对符号后光标移到中间。
     * 不依赖用户在编辑器里写 `{Left}`：只要提交的文本本身是一对括号就自动处理。
     */
    private fun bracketMiddleMove(text: String): Int = when (text) {
        "()", "（）", "[]", "【】", "{}", "｛｝", "「」", "『』", "《》", "〈〉", "“”", "‘’" -> 1
        else -> 0
    }

    private fun moveCursorByConnection(ic: android.view.inputmethod.InputConnection, delta: Int) {
        val req = android.view.inputmethod.ExtractedTextRequest()
        val moved = runCatching {
            val ex = ic.getExtractedText(req, 0) ?: return@runCatching false
            val pos = ex.startOffset + ex.selectionEnd
            val target = (pos + delta).coerceAtLeast(0)
            ic.setSelection(target, target)
            val chk = ic.getExtractedText(req, 0) ?: return@runCatching false
            (chk.startOffset + chk.selectionEnd) == target
        }.getOrDefault(false)
        com.azime.input.core.diag.Diag.log("Cursor", "move delta=$delta setSelection=${if (moved) "ok" else "failed"}")
        if (moved) return
        val key = if (delta < 0) android.view.KeyEvent.KEYCODE_DPAD_LEFT
        else android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(kotlin.math.abs(delta)) {
            ic.sendKeyEvent(android.view.KeyEvent(0, 0, 0, 0, 0, 0, key, 0))
        }
    }

    fun afterDeploy(){
        schemasDirty=true
        scope.launch {
            uiState.update{it.copy(showCandidatePanel=false,showSchemaPanel=false,candidates=emptyList(),preedit="",schemas=emptyList())}
            refreshState()
        }
    }
    private fun onKeyAction(action: KeyAction) {
        if(RimeManager.publishing && action!=KeyAction.HideKeyboard)return
        if(RimeManager.isRedeploying() && (action==KeyAction.Deploy || action is KeyAction.SelectSchema)){toast("正在部署，请稍候");return}
        val actionTarget=if(action is KeyAction.Joystick || action is KeyAction.AiCancel) currentInputConnection else null
        val queued = if (action is KeyAction.CharKey) System.nanoTime() else 0L
        if (queued != 0L && android.os.Looper.myLooper() == android.os.Looper.getMainLooper() && measuredView != null) {
            if (drawStart == 0L || queued - drawStart > 1000000000L) drawStart = queued
        }
        scope.launch {
            if (queued != 0L) Perf.queue.add((System.nanoTime() - queued) / 1000)
            // 轮19.4：任意按键让工具栏「复制条」消亡（原来只有上屏才消亡，条会一直占着工具栏）。
            // 仅对真正的按键动作生效——剪贴板面板自身的操作（上屏/收藏/删除/切页）不清除。
            // 轮19.18（按用户要求定稿）：复制条**只有两条消亡途径**——
            //   ① 点击复制条上屏（CommitClipboard）
            //   ② **在复制条上左右划动**（DismissClipStrip，见下）
            // 撤掉 19.17 的「退格键消亡」：强制复制的无效内容不该被逼着先上屏才能清掉；
            // 打字/组词依旧不消亡。
            when (action) {
                is KeyAction.CharKey -> handleChar(action.c)
                is KeyAction.DirectCommit -> {
                    // 中文模式下的单字符先送 Rime（识别反查引导符，如 ` 笔画反查），
                    // 引擎未消费再直出（对齐 xime.az ImeKeyRouter 的符号键盘处理）
                    val text = action.text
                    if (!uiState.value.asciiMode && text.length == 1 && text[0].code < 0x80) {
                        val result = RimeManager.processKey(text[0].code)
                        if (result.processed) {
                            applyResult(result)
                            return@launch
                        }
                    }
                    val ic = currentInputConnection
                    commitToTarget(text)          // 轮19.205：AI 条编辑态 ⇒ 进条内 ✓
                    // 成对括号：上屏后光标自动居中（不依赖 {Left}）
                    val bm = bracketMiddleMove(text)
                    // 括号居中只对真实目标 App 文本有意义；AI 源文文本不入宿主，不做光标回退。
                    if (bm > 0 && ic != null && !com.azime.input.core.ai.AiSession.isActive()) {
                        moveCursorByConnection(ic, -bm)
                    }
                    pushUndo(text)
                    uiState.update { it.copy(shiftOn = false) }
                    refreshState()
                }
                KeyAction.Shift -> uiState.update { it.copy(shiftOn = !it.shiftOn, capsOn = false) }
                // 先交给 Rime 删除未确认编码，再删除 AI 原文；不能越过编码直接删正文。
                KeyAction.Backspace -> handleBackspace()
                KeyAction.Space -> {
                    // 抄 xime.az ImeKeyRouter "space"：以引擎实时组词状态（inputText）
                    // 为准，非组词状态一律直出空格。不依赖 UI state（残留态曾吞空格）：
                    // 组词中 → 选首选/顶屏；非组词 → commitText(" ")
                    val composing = RimeManager.getProcessResult().inputText.isNotEmpty()
                    if (!composing) {
                        commitToTarget(" ")
                        pushUndo(" ")
                        refreshState()
                    } else {
                        applyResult(RimeManager.processKey(KEY_SPACE))
                    }
                }
                KeyAction.Enter -> handleEnter()
                KeyAction.ToggleSymbols -> {
                    val target = if (uiState.value.page == "main") KeyboardManager.preferredPage() else "main"
                    uiState.update { it.copy(page = target) }
                }
                KeyAction.ToggleAscii -> {
                    val ascii = RimeManager.toggleAsciiMode()
                    uiState.update { it.copy(asciiMode = ascii, shiftOn = false) }
                    refreshState()
                }
                is KeyAction.Candidate -> {
                    val selected = uiState.value.candidates.getOrNull(action.index)?.text ?: ""
                    RimeManager.selectCandidate(action.index)
                    if (selected.isNotEmpty()) pushUndo(selected)
                    applyResult(RimeManager.getProcessResult())
                }
                is KeyAction.SelectSchema -> {
                    // 部署进行中 switchSchema 会直接返回 false——给出提示而非静默失败
                    val ok = runCatching { RimeManager.switchSchema(action.schemaId) }.getOrDefault(false)
                    if (ok) {
                        // 轮13：记录组内上次使用的方案（重写 schema_list 时置首 → 部署后回落即回到它）
                        runCatching { RimeManager.recordGroupSchema(applicationContext, action.schemaId) }
                        schemasDirty = true // 轮19.7
                        uiState.update { it.copy(statusMessage = "") }
                        refreshState()
                    } else {
                        uiState.update { it.copy(statusMessage = "引擎部署中，请稍后重试") }
                    }
                }
                is KeyAction.SelectSchemaGroup -> {
                    // 轮18.2（trime2 架构）：在线切组——destroy 引擎 → 新组目录重 init → 部署。
                    // 不再杀进程（旧实现 apply()+exit(0) 落盘竞态 = 切组失败 + 闪退感）。
                    uiState.update { it.copy(statusMessage = "正在切换方案组，部署中…") }
                    RimeManager.switchSchemaGroupOnline(applicationContext, action.groupId) { ok ->
                        // 轮19.7：切组后方案名缓存与列表都要失效重取
                        RimeManager.clearDisplayNameCache()
                        schemasDirty = true
                        uiState.update {
                            it.copy(
                                statusMessage = if (ok) "" else "切换失败，请重试",
                                ready = ok,
                                schemaName = if (ok) RimeManager.currentSchema() else it.schemaName,
                                schemas = if (ok) RimeManager.availableSchemas() else it.schemas,
                            )
                        }
                        if (ok) scope.launch { refreshState() }
                    }
                }
                KeyAction.ToggleVoiceInput -> handleVoiceToggle()
                // 轮19.116：手写板（工具栏「手写」/ 编辑器动作 handwriting / 内置功能都到这 ✓）
                KeyAction.OpenHandwriting -> uiState.update { it.copy(showHandwritingPad = true) }
                KeyAction.CloseHandwriting -> uiState.update {
                    it.copy(showHandwritingPad = false, hwCandidates = emptyList())
                }
                // 轮19.124：上屏任意文本（手写识别结果 ✓ 走 composing 替换路径 ✓ 不会重复 ✓）
                // 轮19.126：手写结果回传（工具栏显示 ✓）
                is KeyAction.HwCandidates -> uiState.update {
                    it.copy(hwCandidates = action.items.take(if (action.items.isEmpty()) 0 else 9))
                }
                is KeyAction.CommitText -> {
                    // 菜单/候选等显式文本都走同一目标路由；AI 激活时不再写宿主 App。
                    commitToTarget(action.text)
                }
                // 条内文本被用户编辑（光标/选区变化由 UI 持续写入 AiSession）⇒ 仅重译。
                is KeyAction.AiEditChanged -> scheduleAiEditTranslate()
                // 轮19.207：刚选定 AI 功能 ⇒ 条内为空时带入选中文字（选中优先，不读剪贴板 ✓），
                // 实时模式（翻译/润色）立刻跑一次。
                is KeyAction.AiModePicked -> {
                    invalidateAi()
                    val ai0 = com.azime.input.core.ai.AiSession
                    if (ai0.edit.text.isEmpty()) {
                        val sel = ai0.inputFrom(currentInputConnection)
                        if (sel.isNotBlank()) {
                            ai0.edit = androidx.compose.ui.text.input.TextFieldValue(
                                sel, androidx.compose.ui.text.TextRange(sel.length),
                            )
                        }
                    }
                    if (ai0.mode == com.azime.input.core.ai.AiSession.Mode.TRANSLATE ||
                        ai0.mode == com.azime.input.core.ai.AiSession.Mode.POLISH
                    ) {
                        scheduleAiEditTranslate()
                    }
                    refreshState()
                }
                // 轮19.208：确定——翻译/润色固化译文；续写/对话执行 AI 上屏。
                is KeyAction.AiConfirm -> {
                    aiConfirmRun()
                    refreshState()
                }
                is KeyAction.AiCancel -> {
                    if(currentInputConnection !== actionTarget) return@launch
                    invalidateAi()
                    // Keep the displayed host composition. Empty replacement would delete it.
                    runCatching { actionTarget?.finishComposingText() }
                    RimeManager.clearComposition()
                    com.azime.input.core.ai.AiSession.turnOff()
                    refreshState()
                }
                is KeyAction.ToggleSwitch -> {
                    RimeManager.setOption(action.name, !RimeManager.getOption(action.name))
                    refreshState()
                }
                // 轮19.152：滑动开关提交 ✓ —— 单选项 = 布尔（index≥1 为开 ✓）；
                // 多态开关 = 互斥：目标档位置 true，其余全部 false ✓
                is KeyAction.SetSwitch -> {
                    if (action.options.size == 1) {
                        RimeManager.setOption(action.options[0], action.index >= 1)
                    } else {
                        action.options.forEachIndexed { j, opt ->
                            RimeManager.setOption(opt, j == action.index)
                        }
                    }
                    refreshState()
                }
                KeyAction.PageDown -> {
                    // 轮19.159：**keysym 修正** ✓ —— 原来 0xFF55 其实是 XK_Prior（Page**Up**）✗
                    // 0xFF56 = XK_Next（PageDown）✗ 结果"点翻页没动作"✗
                    RimeManager.processKey(KEY_PAGE_DOWN)
                    applyResult(RimeManager.getProcessResult())
                }

                // ── 扩展动作 ──
                is KeyAction.Resolved -> {
                    when (val resolved = ActionResolver.resolveAction(action.value)) {
                        is ResolvedAction.Commit -> {
                            val ic = currentInputConnection
                            if (ic != null) {
                                commitToTarget(resolved.text)   // 轮19.205 ✓
                                ic.beginBatchEdit()
                                ic.endBatchEdit()
                                // 轮19.19：**光标回退必须在 batch 之外做**——batch 内
                                // getExtractedText 常返回提交前的过期快照，导致 setSelection
                                // 算错位置（19.12 的括号居中就是这么失效的）。
                                // 约定：delta 负 = 左移。{Left} → 左移；括号对无 {Left} 时自动居中
                                val raw = resolved.moveLeft - resolved.moveRight
                                var delta = -raw
                                if (raw == 0) delta = -bracketMiddleMove(resolved.text)
                                if (delta != 0) moveCursorByConnection(ic, delta)
                                pushUndo(resolved.text)
                            }
                        }
                        is ResolvedAction.Command -> runCommand(resolved.ident)
                        null -> {}
                    }
                }
                KeyAction.DeleteAll -> deleteAllText()
                KeyAction.Undo -> undo()
                KeyAction.Redo -> redo()
                // 轮19.19：单手模式循环（off→left→right）+ 悬浮模式开关；
                // layoutRev 自增用于强制键盘重组（只改 prefs 不会触发重组）
                // 轮19.20：工具栏「单手」= 开关（关↔开），空白处箭头 = 切左右手
                KeyAction.ToggleHandMode -> {
                    val on = KeyboardManager.handMode() != KeyboardManager.HAND_OFF
                    val next = if (on) KeyboardManager.HAND_OFF else KeyboardManager.handMode().let { prev ->
                        if (prev == KeyboardManager.HAND_OFF) KeyboardManager.HAND_LEFT else prev
                    }
                    KeyboardManager.setHandMode(if (on) KeyboardManager.HAND_OFF else next)
                    uiState.update { it.copy(layoutRev = it.layoutRev + 1, statusMessage = if (on) "单手模式：关闭" else "单手模式：开启") }
                }
                KeyAction.SwitchHandSide -> {
                    val next = if (KeyboardManager.handMode() == KeyboardManager.HAND_LEFT) {
                        KeyboardManager.HAND_RIGHT
                    } else {
                        KeyboardManager.HAND_LEFT
                    }
                    KeyboardManager.setHandMode(next)
                    uiState.update { it.copy(layoutRev = it.layoutRev + 1, statusMessage = "单手模式：" + if (next == KeyboardManager.HAND_LEFT) "左手" else "右手") }
                }
                // 轮19.34：唤起系统输入法选择器
                KeyAction.SwitchIme -> runCatching {
                    val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    imm?.showInputMethodPicker()
                }
                KeyAction.ToggleFloatKeyboard -> {
                    val on = !KeyboardManager.floatKeyboard()
                    KeyboardManager.setFloatKeyboard(on)
                    if (!on) KeyboardManager.resetFloatKbdPos()
                    // 轮19.21：**立即**重设窗口布局（否则切换后窗口仍是键盘高度，
                    // 键盘往上拖会被窗口裁掉——用户截图里只看见下面两行就是这个原因）
                    runCatching { applyKeyboardWindowLayout() }
                    uiState.update { it.copy(layoutRev = it.layoutRev + 1, statusMessage = if (on) "悬浮模式：拖动顶部横条移动" else "") }
                }
                KeyAction.BackspaceSelectStart -> startSelectBack()
                is KeyAction.BackspaceSelectTo -> moveSelectBack(action.charsFromAnchor)
                KeyAction.DeleteSelection -> deleteSelection()
                KeyAction.CapsLock -> uiState.update { it.copy(capsOn = !it.capsOn, shiftOn = false) }
                is KeyAction.OpenPage -> uiState.update { it.copy(page = action.page) }
                is KeyAction.SwitchPage -> uiState.update { it.copy(page = action.page) }
                is KeyAction.Joystick -> if(actionTarget!=null && currentInputConnection===actionTarget) {
                    if(action.select) extendByRing(actionTarget,action.dx,action.gesture) else joystickMove(action.dx)
                }
                is KeyAction.SetJoystickMode -> uiState.update { it.copy(joystickMode = action.mode) }
                KeyAction.OpenSettings -> {
                    val intent = Intent(this@AZimeService, SettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }
                KeyAction.OpenKeyboardEditor -> {
                    // 反馈轮16：O 菜单「键盘编辑」直达布局编辑器
                    val intent = Intent(this@AZimeService, KeyboardEditorActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }
                KeyAction.HideKeyboard -> requestHideSelf(0)
                KeyAction.Deploy -> {
                    // 重新部署方案（○ 菜单 / 方案设置页）
                    uiState.update { it.copy(statusMessage = "正在重新部署方案…") }
                    toast("后台独立编译中，请勿修改方案")
                    val ok=RimeManager.deployImportedSchemas(applicationContext)
                    toast(if(ok) "Rime 1.19.2 部署及加载成功" else "部署或重新加载失败，请检查方案与日志")
                }
                KeyAction.ToggleThemeMode -> {
                    // 反馈轮12：O 菜单亮暗切换——跟随系统时按当前实际状态取反，
                    // themeRev++ 强制 uiState 变化 → 键盘立即重组换色
                    val sysDark = (resources.configuration.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                    val next = if (com.azime.input.core.theme.KeyboardTheme.isDark(sysDark)) {
                        com.azime.input.core.theme.KeyboardTheme.MODE_LIGHT
                    } else {
                        com.azime.input.core.theme.KeyboardTheme.MODE_DARK
                    }
                    com.azime.input.core.theme.KeyboardTheme.setMode(next)
                    uiState.update { it.copy(themeRev = it.themeRev + 1) }
                    // 轮19.27：立即刷新系统底部栏颜色（否则要重开键盘才变）
                    applyWindowBarColors()
                }
                KeyAction.ToggleClipboardPanel ->
                    uiState.update {
                        it.copy(
                            showClipboardPanel = !it.showClipboardPanel,
                            showMenuPanel = false,
                            showSchemaPanel = false,
                        )
                    }
                // 轮19.11：方案快捷面板（与其它面板互斥）
                KeyAction.ToggleSchemaPanel ->
                    uiState.update {
                        it.copy(
                            showSchemaPanel = !it.showSchemaPanel,
                            showMenuPanel = false,
                            showClipboardPanel = false,
                            showCandidatePanel = false,
                        )
                    }
                KeyAction.ToggleMenuPanel ->
                    uiState.update { it.copy(showMenuPanel = !it.showMenuPanel) }
                // 轮19.18：复制条左右划动 → 只消亡不上屏（并记住，避免被剪贴板回调复活）
                KeyAction.DismissClipStrip -> {
                    val ck = uiState.value.clipText.take(80)
                    dismissedClip = ck
                    lastCommittedClip = ck
                    com.azime.input.core.diag.Diag.log("Clip", "dismiss by swipe/长按")
                    uiState.update { it.copy(clipText = "", clipAtMs = 0L, clipFull = "") }
                }
                is KeyAction.CommitClipboard -> {
                    commitToTarget(action.text)
                    if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(action.text)
                    // 轮19.25：**必须按 take(80) 记**——readClipboard 用的是 `text.take(80)` 比对，
                    // 19.24 把上屏文本换成了完整长文本却直接赋给 lastCommittedClip ⇒ 长文本永远比不中，
                    // 上屏后又被剪贴板回调塞回工具栏（用户反馈「点击上屏也不能消亡」）。
                    val ck = action.text.take(80)
                    lastCommittedClip = ck
                    dismissedClip = ck
                    com.azime.input.core.diag.Diag.log("Clip", "commit+clear len=${action.text.length}")
                    // 上屏后条目消失 + 面板收起，不干扰后续输入
                    uiState.update {
                        it.copy(
                            clipText = "", clipAtMs = 0L, clipFull = "",
                            showClipboardPanel = false, showMenuPanel = false,
                        )
                    }
                }
                is KeyAction.SetToolbarItems -> {
                    KeyboardManager.setToolbarItems(action.ids)
                    uiState.update { it.copy(toolbarRev = it.toolbarRev + 1) }
                }
                KeyAction.ToggleCandidatePanel -> {
                    val open = !uiState.value.showCandidatePanel
                    uiState.update { it.copy(showCandidatePanel = open) }
                    // 轮19.159：打开面板 → **逐页收集全部候选** ✓（面板上下滑动显示，不翻页 ✓）
                    if (open) {
                        val (all, ps) = collectAllCandidates()
                        uiState.update { it.copy(allCandidates = all, allCandPageSize = ps) }
                    }
                }
                // 轮19.159：面板点击候选（全局下标）→ 跳到该候选所在页 + 页内选择 ✓
                is KeyAction.CandidateGlobal -> {
                    val ps = uiState.value.allCandPageSize.coerceAtLeast(1)
                    val targetPage = action.index / ps
                    val offset = action.index % ps
                    var r = RimeManager.getProcessResult()
                    var guard = 0
                    while (r.hasPrevPage && guard++ < MAX_COLLECT_PAGES) {   // 先回首页 ✓
                        RimeManager.processKey(KEY_PAGE_UP)
                        r = RimeManager.getProcessResult()
                    }
                    repeat(targetPage) { RimeManager.processKey(KEY_PAGE_DOWN) }
                    val selected = RimeManager.getProcessResult().candidates.getOrNull(offset)?.text ?: ""
                    RimeManager.selectCandidate(offset)
                    if (selected.isNotEmpty()) pushUndo(selected)
                    applyResult(RimeManager.getProcessResult())
                }
                KeyAction.PageUp -> {
                    // 轮19.159：同上修正（原 0xFF54 = XK_Down ✗ ⇒ 改成 0xFF55 = XK_Prior/PageUp ✓）
                    RimeManager.processKey(KEY_PAGE_UP)
                    applyResult(RimeManager.getProcessResult())
                }

                // ── 剪贴板面板（jqb 风格：历史/收藏 + ︙菜单） ──
                is KeyAction.SetClipTab -> uiState.update {
                    it.copy(clipTab = if (action.tab == "phrase") "phrase" else "clipboard")
                }
                is KeyAction.CommitClipText -> {
                    commitToTarget(action.text)
                    if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(action.text)
                }
                is KeyAction.ClipFav -> {
                    if (!phraseItems.contains(action.text)) phraseItems.add(0, action.text)
                    saveJsonList(phraseFile, phraseItems)
                    uiState.update { it.copy(phraseItems = phraseItems.toList()) }
                }
                is KeyAction.ClipDelete -> {
                    if (action.list == "phrase") {
                        if (action.index in phraseItems.indices) {
                            phraseItems.removeAt(action.index)
                            saveJsonList(phraseFile, phraseItems)
                            uiState.update { it.copy(phraseItems = phraseItems.toList()) }
                        }
                    } else {
                        if (action.index in clipHistory.indices) {
                            clipHistory.removeAt(action.index)
                            saveJsonList(clipHistoryFile, clipHistory)
                            uiState.update { it.copy(clipHistory = clipHistory.toList()) }
                        }
                    }
                }
                is KeyAction.ClipTop -> {
                    if (action.list == "phrase" && action.index in phraseItems.indices) {
                        val item = phraseItems.removeAt(action.index)
                        phraseItems.add(0, item)
                        saveJsonList(phraseFile, phraseItems)
                        uiState.update { it.copy(phraseItems = phraseItems.toList()) }
                    } else if (action.list != "phrase" && action.index in clipHistory.indices) {
                        val item = clipHistory.removeAt(action.index)
                        clipHistory.add(0, item)
                        saveJsonList(clipHistoryFile, clipHistory)
                        uiState.update { it.copy(clipHistory = clipHistory.toList()) }
                    }
                }
                is KeyAction.ClipClear -> {
                    if (action.list == "phrase") {
                        phraseItems.clear()
                        saveJsonList(phraseFile, phraseItems)
                        uiState.update { it.copy(phraseItems = emptyList()) }
                    } else {
                        clipHistory.clear()
                        saveJsonList(clipHistoryFile, clipHistory)
                        uiState.update { it.copy(clipHistory = emptyList()) }
                    }
                }
                is KeyAction.ClipSplit -> {
                    // 轮19.1 分词：按空白/中英标点切分，词条插到历史最前（顺序保持原文）
                    val parts = action.text
                        .split(Regex("[\\s，。！？；：、,.!?;:（）()\\[\\]【】「」《》\"'“”‘’·…—]+"))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .take(50)
                    if (parts.isNotEmpty()) {
                        for (p in parts.asReversed()) {
                            clipHistory.remove(p)
                            clipHistory.add(0, p)
                        }
                        while (clipHistory.size > 100) clipHistory.removeAt(clipHistory.size - 1)
                        saveJsonList(clipHistoryFile, clipHistory)
                        uiState.update {
                            it.copy(
                                clipHistory = clipHistory.toList(),
                                statusMessage = "已分词 ${parts.size} 条",
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * 执行布局动作里的**内置功能**（轮19.43：去除 preset_keys 后，动作只走这里）。
     * 名称对齐 RIME 内置功能；大小写/下划线/连字符容错（统一小写 + `-`→`_`）。
     */
    private suspend fun runCommand(rawIdent: String) {
        val ic = currentInputConnection
        val ident = rawIdent.trim().lowercase().replace('-', '_')
        when (ident) {
            // RIME 风格别名
            "escape" -> runCommand("esc")
            "clear" -> RimeManager.clearComposition()
            "return", "enter" -> runCommand("newline")
            "prior" -> runCommand("page_up")
            "next" -> runCommand("page_down")
            "ascii_mode" -> onKeyAction(KeyAction.ToggleAscii)
            "switch_ime" -> onKeyAction(KeyAction.SwitchIme)
            "clipboard" -> onKeyAction(KeyAction.ToggleClipboardPanel)
            // 轮19.116：手写板 —— 键盘编辑器里写 handwriting / handwrite 都能唤出 ✓
            "handwriting", "handwrite", "hand_write" -> onKeyAction(KeyAction.OpenHandwriting)
            "hide" -> onKeyAction(KeyAction.HideKeyboard)
            "menu" -> onKeyAction(KeyAction.ToggleMenuPanel)
            "deploy" -> onKeyAction(KeyAction.Deploy)
            // 轮19.52 新增内置动作
            "date" -> {
                val s = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                    .format(java.util.Date())
                commitToTarget(s); if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(s)
            }
            "time" -> {
                val s = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date())
                commitToTarget(s); if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(s)
            }
            "chinesedate" -> {
                val now = java.util.Calendar.getInstance()
                val s = com.azime.input.utils.LunarCalendar.toChineseString(
                    now.get(java.util.Calendar.YEAR),
                    now.get(java.util.Calendar.MONTH) + 1,
                    now.get(java.util.Calendar.DAY_OF_MONTH),
                )
                if (s.isNotEmpty()) { commitToTarget(s); if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(s) }
            }
            "repeatcommit" -> {
                // 重复上一次上屏文本（含空格/换行等，由 pushUndo 记录）
                lastCommittedText?.takeIf { it.isNotEmpty() }?.let { commitToTarget(it) }
            }
            "toggle_ascii" -> onKeyAction(KeyAction.ToggleAscii)
            "newline" -> {
                commitToTarget("\n")
                if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo("\n")
            }
            "backspace" -> handleBackspace()
            "delete" -> ic?.deleteSurroundingText(0, 1)
            "space" -> {
                commitToTarget(" ")
                if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(" ")
            }
            "tab" -> commitToTarget("\t")
            "esc" -> RimeManager.clearComposition()
            "left" -> ic?.sendKeyEvent(android.view.KeyEvent(0, 0, 0, 0, 0, 0, android.view.KeyEvent.KEYCODE_DPAD_LEFT, 0))
            "right" -> ic?.sendKeyEvent(android.view.KeyEvent(0, 0, 0, 0, 0, 0, android.view.KeyEvent.KEYCODE_DPAD_RIGHT, 0))
            "up" -> ic?.sendKeyEvent(android.view.KeyEvent(0, 0, 0, 0, 0, 0, android.view.KeyEvent.KEYCODE_DPAD_UP, 0))
            "down" -> ic?.sendKeyEvent(android.view.KeyEvent(0, 0, 0, 0, 0, 0, android.view.KeyEvent.KEYCODE_DPAD_DOWN, 0))
            "page_up" -> applyResult(RimeManager.processKey(0xFF54))
            "page_down" -> applyResult(RimeManager.processKey(0xFF55))
            "home" -> ic?.sendKeyEvent(android.view.KeyEvent(0, 0, 0, 0, 0, 0, android.view.KeyEvent.KEYCODE_MOVE_HOME, 0))
            "end" -> ic?.sendKeyEvent(android.view.KeyEvent(0, 0, 0, 0, 0, 0, android.view.KeyEvent.KEYCODE_MOVE_END, 0))
            "select_all" -> ic?.run {
                val before = (getTextBeforeCursor(MAX_TEXT, 0) ?: "").toString()
                val sel = (getSelectedText(0) ?: "").toString()
                val after = (getTextAfterCursor(MAX_TEXT, 0) ?: "").toString()
                val all = before + sel + after
                if (all.isNotEmpty()) setSelection(0, all.length)
            }
            "copy" -> ic?.getSelectedText(0)?.let { text ->
                clipboardManager.setPrimaryClip(android.content.ClipData.newPlainText("azime", text))
            }
            "cut" -> ic?.getSelectedText(0)?.let { text ->
                clipboardManager.setPrimaryClip(android.content.ClipData.newPlainText("azime", text))
                ic.commitText("", 1)
            }
            "paste" -> {
                val clip = runCatching { clipboardManager.primaryClip }.getOrNull()
                val text = clip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    commitToTarget(text)
                    if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(text)
                }
            }
            "caps_lock" -> uiState.update { it.copy(capsOn = !it.capsOn, shiftOn = false) }
            "shift" -> uiState.update { it.copy(shiftOn = !it.shiftOn) }
            "delete_all" -> deleteAllText()
            "undo" -> undo()
            "toggle_symbols" -> onKeyAction(KeyAction.ToggleSymbols)
            "choose_page" -> {} // UI 层气泡处理
            else -> if (ident.startsWith("page:")) {
                uiState.update { it.copy(page = ident.removePrefix("page:")) }
            }
        }
    }

    /** 记录一次「上屏」操作（撤回时删除该文本）。 */
    private fun pushUndo(text: String) {
        if (text.isEmpty()) return
        lastCommittedText = text   // 轮19.52：记住最近一次上屏，供 RepeatCommit 复用
        undoStack.addLast(UndoOp(text, isDelete = false))
        while (undoStack.size > 50) undoStack.removeFirst()
        redoStack.clear() // 新操作使 redo 失效（标准撤销语义）
    }

    /** 记录一次「删除」操作（撤回时恢复该文本）。 */
    private fun pushDeleted(text: String) {
        if (text.isEmpty()) return
        undoStack.addLast(UndoOp(text, isDelete = true))
        while (undoStack.size > 50) undoStack.removeFirst()
        redoStack.clear()
    }

    /**
     * 撤回（退格下滑）：按栈顶操作类型反向执行——
     * DELETE → 重新插入被删文本（恢复）；INSERT → 删除刚上屏的文本（撤销上屏）。
     */
    private suspend fun undo() {
        val op = undoStack.removeLastOrNull() ?: return
        val ic = currentInputConnection ?: return
        if (op.isDelete) {
            ic.commitText(op.text, 1)      // 原操作是删除 → 撤销 = 恢复
            redoStack.addLast(UndoOp(op.text, isDelete = false)) // 重做 = 再删掉
        } else {
            ic.deleteSurroundingText(op.text.length, 0)          // 原操作是插入 → 撤销 = 删除
            redoStack.addLast(UndoOp(op.text, isDelete = true))  // 重做 = 再插入
        }
        while (redoStack.size > 50) redoStack.removeFirst()
        refreshState()
    }

    /** 轮19.17：重做（与 undo 对称，反向压回 undo 栈）。 */
    private suspend fun redo() {
        val op = redoStack.removeLastOrNull() ?: return
        val ic = currentInputConnection ?: return
        if (op.isDelete) {
            ic.commitText(op.text, 1)
            undoStack.addLast(UndoOp(op.text, isDelete = false))
        } else {
            ic.deleteSurroundingText(op.text.length, 0)
            undoStack.addLast(UndoOp(op.text, isDelete = true))
        }
        while (undoStack.size > 50) undoStack.removeFirst()
        refreshState()
    }

    /** 上滑全删：删除光标前后全部文本。 */
    private suspend fun deleteAllText() {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(MAX_TEXT, 0) ?: ""
        val after = ic.getTextAfterCursor(MAX_TEXT, 0) ?: ""
        if (before.isNotEmpty() || after.isNotEmpty()) {
            pushDeleted(before.toString() + after.toString()) // 全删内容可撤回恢复
            ic.deleteSurroundingText(before.length, after.length)
        }
        RimeManager.clearComposition()
        refreshState()
    }

    /** 退格左滑进入选择模式：记锚点（组合中由 UI 侧拦截不会到达）。 */
    private fun startSelectBack() {
        val ic = currentInputConnection ?: return
        val before = (ic.getTextBeforeCursor(MAX_TEXT, 0) ?: "").length
        selectAnchor = before
        selectCursor = before
    }

    /** 退格左滑位移换算：moved 为相对锚点的字符偏移（负值向左），右滑回退不超过锚点。 */
    private fun moveSelectBack(moved: Int) {
        val ic = currentInputConnection ?: return
        if (selectAnchor < 0) return
        val target = (selectAnchor + moved).coerceIn(0, selectAnchor)
        if (target != selectCursor) {
            ic.setSelection(target, selectAnchor)
            selectCursor = target
        }
    }

    /** 退格左滑松手：删除选区（空选区安全跳过）。 */
    private suspend fun deleteSelection() {
        val ic = currentInputConnection ?: return
        val sel = ic.getSelectedText(0)?.toString().orEmpty()
        if (sel.isNotEmpty()) {
            pushDeleted(sel) // 删除的选区可撤回恢复
            ic.commitText("", 1)
        }
        selectAnchor = -1
        selectCursor = -1
        refreshState()
    }

    /** 红摇杆：cursor 模式 1 字/步；pointer（快捷指针）10 字/步远距跳转。 */
    private fun extendByRing(ic:android.view.inputmethod.InputConnection, dx:Int, gesture:Long) {
        val ex=runCatching{ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(),0)}.getOrNull()
        val text=ex?.text
        if(ex!=null && text!=null && ex.selectionStart>=0 && ex.selectionEnd>=0){
            if(selectionGesture!=gesture || joystickAnchor<0){
                selectionGesture=gesture
                joystickAnchor=ex.startOffset+ex.selectionStart
                selectionEnd=ex.startOffset+ex.selectionEnd
            }
            var p=selectionEnd-ex.startOffset
            if(p in 0..text.length){
                repeat(kotlin.math.abs(dx).coerceAtMost(48)) {
                    if(dx<0 && p>0) p=Character.offsetByCodePoints(text,p,-1)
                    if(dx>0 && p<text.length) p=Character.offsetByCodePoints(text,p,1)
                }
                val dest=ex.startOffset+p
                if(dest!=selectionEnd && runCatching{ic.setSelection(joystickAnchor,dest)}.getOrDefault(false)){
                    selectionEnd=dest
                    return
                }
            }
        }
        joystickAnchor=-1
        val key=if(dx<0) android.view.KeyEvent.KEYCODE_DPAD_LEFT else android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(kotlin.math.abs(dx).coerceAtMost(48)) {
            val now=android.os.SystemClock.uptimeMillis()
            for(a in 0..1) ic.sendKeyEvent(android.view.KeyEvent(now,now,a,key,0,android.view.KeyEvent.META_SHIFT_ON))
        }
    }
    private fun joystickMove(dx: Int) {
        val ic = currentInputConnection ?: return
        val stride = if (uiState.value.joystickMode == "pointer") 10 else 1
        val before = (ic.getTextBeforeCursor(MAX_TEXT, 0) ?: "").length
        val after = (ic.getTextAfterCursor(MAX_TEXT, 0) ?: "").length
        val target = (before + dx * stride).coerceIn(0, before + after)
        ic.setSelection(target, target)
        joystickAnchor = -1
    }

    /**
     * 轮19.55：第二/第三候选键。命中且候选足够时选中对应候选并返回 true。
     * @param code 触发键的 code（字符本身，或 "shift" / "symbols"）
     */
    private suspend fun handleChar(c: Char) {
        val state = uiState.value
        // emoji / 非字母符号直出
        if (c.code > 0x7F) {
            commitToTarget(c.toString())
            pushUndo(c.toString())
            return
        }
        // 英文模式 / 临时 shift / 大写锁定：字母直出，不进编码
        if (state.asciiMode || state.shiftOn || state.capsOn) {
            val text = when {
                state.shiftOn -> c.uppercaseChar()
                state.capsOn && c.isLetter() -> c.uppercaseChar()
                else -> c
            }
            commitToTarget(text.toString())
            pushUndo(text.toString())
            uiState.update { it.copy(shiftOn = false) }
            return
        }
        val result = RimeManager.processKey(c.lowercaseChar().code)
        if (result.processed) {
            applyResult(result)
            return
        }
        // 编码未消费（如数字/标点无菜单时）：直接上屏
        commitToTarget(c.toString())
        pushUndo(c.toString())
        refreshState()
    }

    /**
     * 退格：组合存在时 librime 消费（缩组合）；组合为空时**发送标准退格键事件** ✓
     *
     * 轮19.150（用户反馈"酷安自带表情也要按多次退格才删得掉，trime2 没这个问题"✗）：
     * 根因不在某个 App 的表情格式，而在**删除路径**本身 ——
     * 以前由我们自己 `ic.deleteSurroundingText(n, 0)`，而微信 / 酷安这类 App 的表情
     * 在编辑框里的底层文本是 `[微笑]` / `[酷安]` 短代码（ImageSpan 只是渲染层），
     * 它们靠**自己处理退格键事件**来整段删表情 token；我们不走键事件 ⇒
     * App 的整段删逻辑永远不触发 ⇒ 每次只删掉 1 个码元（`]`）⇒ 要按多次 ✗。
     * trime2 等输入法没这个问题，正因为它们发的是标准 KEYCODE_DEL（= 硬件键盘路径）✓。
     *
     * ⇒ 现在退格一律发键事件，把「删多少」交还给 App 决定：
     *   - 自有表情 App：整段删 token ✓（不再需要逐 App 打补丁 ✓）
     *   - 普通 EditText：系统删除本身是 emoji-aware（ZWJ / 变形选择符 / 国旗整簇删 ✓）
     *
     * 19.145/19.146 的字素簇 / 短代码识别**不再用于删除**，只用于撤回记录的长度估算 ✓
     * （键事件路径拿不到 App 实际删除量，按识别出的 token 长度记 ——
     *   普通文本精确 ✓ 短代码表情在识别出时也精确 ✓ 未知格式宁少勿多 ✓）
     */
    /**
     * 轮19.159：**逐页收集全部候选** ✓（用户要求"全部显示 + 上下滑动"✓ 参考 trime2 脚本语义 ✓）
     * 步骤：先回首页 → 逐页 PageDown 收集 → **回到原页** ✓（原页 = 从首页向下 up 次的页 ✓）
     * 上限 [MAX_COLLECT_PAGES] 页（native 调用很快，但超长候选表要设护栏 ✓）
     */
    private fun collectAllCandidates(): Pair<List<com.azime.input.core.rime.Candidate>, Int> {
        var r = RimeManager.getProcessResult()
        var up = 0
        while (r.hasPrevPage && up < MAX_COLLECT_PAGES) {
            RimeManager.processKey(KEY_PAGE_UP)
            r = RimeManager.getProcessResult()
            up++
        }
        val pages = mutableListOf<List<com.azime.input.core.rime.Candidate>>()
        while (pages.size < MAX_COLLECT_PAGES) {
            r = RimeManager.getProcessResult()
            val cur = r.candidates
            if (cur.isEmpty()) break
            pages.add(cur.map { it.toCandidate() })
            if (!r.hasNextPage) break
            RimeManager.processKey(KEY_PAGE_DOWN)
        }
        // 回到原页 ✓（收集后停在末页，向上回 (页数-1-原页下标) 次 ✓）
        repeat((pages.size - 1 - up).coerceAtLeast(0)) { RimeManager.processKey(KEY_PAGE_UP) }
        return pages.flatten() to (pages.firstOrNull()?.size ?: 0)
    }

    private suspend fun handleBackspace() {
        val result = RimeManager.processKey(KEY_BACKSPACE)
        if (result.processed) {
            applyResult(result)
            return
        }
        val ai = com.azime.input.core.ai.AiSession
        if (ai.isActive()) {
            ai.backspaceAtCursor()
            scheduleAiEditTranslate()
            refreshState()
            return
        }
        val ic = currentInputConnection
        if (ic != null) {
            // 轮19.159：**有选中文本 ⇒ 先删选区** ✓（用户反馈"全选后单击退格删不掉"✗）
            // 原因：sendKeyEvent 路径在部分 App 里不处理选区 ✗ ⇒ 改用 commitText("", 1) 替换选区 ✓
            val sel = runCatching { ic.getSelectedText(0) }.getOrNull()
            var selLen = sel?.length ?: 0
            if (selLen == 0) {
                selLen = runCatching {
                    val st = ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
                    ((st?.selectionEnd ?: 0) - (st?.selectionStart ?: 0)).coerceAtLeast(0)
                }.getOrDefault(0)
            }
            if (selLen > 0) {
                if (!sel.isNullOrEmpty()) pushDeleted(sel.toString())   // 撤回记录 ✓
                runCatching { ic.commitText("", 1) }                    // 空串替换选区 = 删除选中内容 ✓
                refreshState()
                return
            }
            val pre = textBeforeCursor(ic, BACKSPACE_LOOKAHEAD)
            val spanLen = spanBackedLength(pre)
            val emojiLen = if (spanLen > 0) 0 else emoticonTokenLength(pre)
            val n = when {
                spanLen > 0 -> spanLen
                emojiLen > 0 -> emojiLen
                else -> com.azime.input.utils.Grapheme.lastClusterLength(pre)
            }
            if (n > 0) {
                // 诊断只在"值得看"时落盘 ✓（纯字母/汉字单码元不写 ✗ 退格是热路径 ✗）
                if (spanLen > 0 || emojiLen > 0 || n > 1) {
                    com.azime.input.core.diag.Diag.warn(
                        "Del",
                        "pkg=${currentEditorInfo?.packageName} len=${pre.length} span=$spanLen " +
                            "chat=$emojiLen n=$n key-event=true " +
                            "tail=${com.azime.input.utils.Grapheme.hexTail(pre)}",
                    )
                }
                pushDeleted(pre.takeLast(n).toString()) // 撤回记录（长度为估算，见上）
                // 标准退格键事件（= 硬件键盘路径）：微信 / 酷安等 App 表情整段删 ✓
                sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_DEL)
            }
        }
        refreshState()
    }

    /**
     * 读光标前文本，**尽量把样式带出来** ✓
     *
     * 为什么：`getTextBeforeCursor(len, 0)` 在多数编辑器实现里走 `TextUtils.substring` ⇒
     * **样式（ImageSpan / ReplacementSpan）会被丢掉** ✗，`spanBackedLength` 就永远返回 0 ✗。
     * 传入 `GET_TEXT_WITH_STYLES` 才会返回带 span 的 `CharSequence` ✓（个别编辑器不支持 ⇒ 回落到 0 ✓）。
     */
    private fun textBeforeCursor(ic: InputConnection, len: Int): CharSequence {
        runCatching {
            ic.getTextBeforeCursor(len, InputConnection.GET_TEXT_WITH_STYLES)
        }.getOrNull()?.let { if (it.isNotEmpty()) return it }
        return runCatching { ic.getTextBeforeCursor(len, 0) }.getOrNull() ?: ""
    }

    /**
     * 当前输入目标是不是「编辑框里带自有表情 token」的 App ✓（微信 / 酷安 ✓）
     *
     * 轮19.150 起**只影响撤回记录的长度估算** ✓（删除本身已改为标准键事件，不再需要逐 App 区分 ✓）
     */
    private fun isTokenEmojiTarget(): Boolean = currentEditorInfo?.packageName in TOKEN_EMOJI_PKGS

    /**
     * 光标前是不是**一个完整的表情短代码**（`[微笑]` / `[酷安]` ✓）⇒ 返回它占的码元数 ✓（否则 0 ✓）
     *
     * 判据（三条全中才算 ✓，避免把用户手打的方括号当表情 ✗）：
     * 1. 目标 App 是「带自有表情」的 App ✓（微信 / 酷安 ✓；其它 App 不生效 ✓）
     * 2. 光标前最后一码元是 `]`，且**紧邻前方能找到配对的 `[`** ✓（中间不得再有 `]` / 空白 ✗）
     * 3. 括号内是 1~8 个**纯汉字**或**纯 ASCII 字母** ✓ —— 排除 `[1]` / `[a/b]` / `[链接](url)`
     *    这类正常文本 ✗（表情名只由汉字或字母构成 ✓：`[微笑]` `[OK]` `[Emm]` `[酷安]` ✓）
     *
     * 轮19.150 起只用于**撤回记录的长度估算** ✓（删除本身已改为标准键事件 ✓）；
     * 括号内若含数字等其它字符 ⇒ 估算不到（宁少勿多 ✓），删除不受影响 ✓
     */
    private fun emoticonTokenLength(pre: CharSequence): Int {
        if (!isTokenEmojiTarget()) return 0
        val n = pre.length
        if (n < 3 || pre[n - 1] != ']') return 0
        var i = n - 2
        var scanned = 0
        while (i >= 0 && scanned < WECHAT_EMOTICON_MAX_NAME + 1) {
            val c = pre[i]
            if (c == '[') {
                val name = pre.subSequence(i + 1, n - 1)
                return if (isEmoticonName(name)) n - i else 0
            }
            if (c == ']' || c.isWhitespace()) return 0
            i--
            scanned++
        }
        return 0
    }

    /** 括号内是不是合法的表情名（纯汉字 或 纯 ASCII 字母 ✓，长度已由调用方限制 ✓） */
    private fun isEmoticonName(name: CharSequence): Boolean {
        if (name.isEmpty()) return false
        var allCjk = true
        var allLetter = true
        for (c in name) {
            if (!(c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF)) allCjk = false
            if (!(c in 'A'..'Z' || c in 'a'..'z')) allLetter = false
            if (!allCjk && !allLetter) return false
        }
        return true
    }

    /**
     * 光标前**紧邻**的图片/替换 span 覆盖了多少码元 ✓
     *
     * 为什么需要：微信的「表情」是 `ImageSpan`（继承 `ReplacementSpan` ✓），底层文本可能是
     * 1 个占位符、也可能是一串短代码 ✗ —— 按 span 长度删才能「一次删干净」✓
     * @return 0 = 光标前不是 span 结尾（或编辑器没把 span 带出来 ⇒ 交给字素簇兜底 ✓）
     */
    private fun spanBackedLength(pre: CharSequence): Int {
        if (pre.isEmpty()) return 0
        val sp = pre as? android.text.Spanned ?: return 0
        return runCatching {
            var best = 0
            for (s in sp.getSpans(pre.length - 1, pre.length, Any::class.java)) {
                if (s !is android.text.style.ReplacementSpan) continue
                val st = sp.getSpanStart(s)
                val en = sp.getSpanEnd(s)
                if (en >= pre.length && st in 0 until pre.length) best = maxOf(best, en - st)
            }
            minOf(best, pre.length)
        }.getOrDefault(0)
    }

    /** 当前输入框的 EditorInfo（回车键行为判断用）。 */
    private var currentEditorInfo: EditorInfo? = null

    private suspend fun handleEnter() {
        val result = RimeManager.processKey(KEY_RETURN)
        if (result.processed && result.committedText.isNotEmpty()) {
            pushUndo(result.committedText)
            applyResult(result)
            return
        }
        if (result.processed) {
            // 引擎消化了回车（如清空编码），只同步状态
            applyResult(result)
            return
        }
        // 轮19.207/19.208：AI 激活时回车 = 「确定」⇒ 与 AI 条「确定」按钮同一条路径。
        if (com.azime.input.core.ai.AiSession.isActive()) {
            aiConfirmRun()
            refreshState()
            return
        }
        // 无编码时回车：输入框声明了编辑动作（发送/搜索/完成/前往）则触发动作（对齐 xime.az，
        // 微信等聊天应用可用回车直接发送）；多行文本框（NO_ENTER_ACTION）或未声明动作时
        // 发系统回车键（与 xime.az 一致，由应用自行处理换行）。
        val ic = currentInputConnection
        val info = currentEditorInfo
        if (ic != null && info != null) {
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            val noEnterAction = (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
            if (action == EditorInfo.IME_ACTION_GO ||
                action == EditorInfo.IME_ACTION_SEARCH ||
                action == EditorInfo.IME_ACTION_SEND ||
                action == EditorInfo.IME_ACTION_NEXT ||
                action == EditorInfo.IME_ACTION_DONE
            ) {
                if (!noEnterAction) {
                    ic.performEditorAction(action)
                    refreshState()
                    return
                }
            }
        }
        sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_ENTER)
        refreshState()
    }

    /** 把一次按键结果同步到输入框与 UI 状态。 */
    private fun applyResult(result: com.kingzcheung.xime.rime.RimeProcessResult) {
        if (result.committedText.isNotEmpty()) {
            // 所有 Rime 上屏（选候选、空格、顶字、回车）必须走同一目标路由。
            commitToTarget(result.committedText)
            if (!com.azime.input.core.ai.AiSession.isActive()) pushUndo(result.committedText)
        }
        updateFromResult(result)
    }

    private fun updateFromResult(result: com.kingzcheung.xime.rime.RimeProcessResult) {
        // 轮19.24：内容完全一致时**不发射新状态**（StateFlow 值相等即跳过，避免整棵键盘白重组）
        val newList = result.candidates.map { c -> c.toCandidate() }
        val cur = uiState.value
        if (cur.candidates == newList && cur.preedit == result.preeditText &&
            cur.asciiMode == result.isAsciiMode && cur.hasNextPage == result.hasNextPage &&
            cur.hasPrevPage == result.hasPrevPage
        ) return
        // 轮19.114：**嵌入模式** —— 把输入码写进「文本输入框」（composing 预览 ✓）
        // 候选仍由工具栏显示 ✓；工具栏侧通过 preeditForBar 隐藏输入码 ✓（见 KeyboardScreen）
        // 注：候选上屏走既有 commitText ✓ —— 它会**替换 composing 区** ✓ 不会重复 ✓
        // 轮19.126：★ **嵌入模式一律不许 `finishComposingText()`** ✗✗
        // 原因：它会把「预览」**定稿成真文本** ⇒
        //   ① 结束时 commitText 只能**追加** ⇒ 「还还好吧」✗（重复）
        //   ② 退格时预览变真文本、删不掉 ⇒ **要按两次退格** ✗
        // 正确做法：组合结束用 `setComposingText("", 1)` **清预览**（不落字 ✓）；
        // 提交由既有 `commitText` 负责 —— 它会**替换**组合区 ✓ 天然不重复 ✓
        val embedMode = com.azime.input.core.keyboard.KeyboardManager.embedMode()
        // 轮19.208：AI 激活时**不嵌入**（用户反馈：AI 条输入不应把编码/文本嵌进 App ✗）。
        // App composing 只显示 AI 译文（实时翻译链路），编码留在 AI 条/工具栏。
        if (!com.azime.input.core.ai.AiSession.isActive() &&
            (embedMode == "code" || embedMode == "top")
        ) {
            val ic = currentInputConnection
            val preview = if (embedMode == "code") {
                result.preeditText
            } else {
                // 嵌入首选：有编码时才显示首选字（编码清空 ⇒ 预览也清空 ✓）
                if (result.preeditText.isEmpty()) "" else (result.candidates.firstOrNull()?.text ?: "")
            }
            runCatching { ic?.setComposingText(preview, 1) }
            com.azime.input.core.diag.Diag.log("Embed",
                "mode=$embedMode preedit='${result.preeditText}' 预览='$preview' 候选=${result.candidates.size}")
        }
        // 轮19.159：面板开着 ⇒ 输入变化后**重新收集全部候选** ✓（内容保持最新 ✓）
        if (uiState.value.showCandidatePanel) {
            val (all, ps) = collectAllCandidates()
            uiState.update { it.copy(allCandidates = all, allCandPageSize = ps) }
        }
        uiState.update {
            it.copy(
                candidates = newList,
                preedit = result.preeditText,
                asciiMode = result.isAsciiMode.also { now ->
                    // 轮19.21：ascii 状态变化打点（排查「英文模式下 H 长按不出 _」）
                    if (now != it.asciiMode) com.azime.input.core.diag.Diag.log("Ascii", "ascii=$now")
                },
                hasNextPage = result.hasNextPage,
                hasPrevPage = result.hasPrevPage,
                // 编码清空（候选消失）时自动收起更多候选面板
                showCandidatePanel = it.showCandidatePanel && result.candidates.isNotEmpty(),
                // 轮19.15：**打字即消亡**复制条（兜底，覆盖所有按键路径）。
                // 反馈轮12 曾特意做成「组词不清空」，但用户明确要求「直接打字也要消失」。
                // 轮19.17：组词**不再**消亡复制条（只有「点击上屏」与「无候选时按退格」两条途径）
            )
        }
    }

    private suspend fun refreshState() {
        val result = RimeManager.getProcessResult()
        updateFromResult(result)
        // 轮19.7：方案列表改为**按需刷新**（schemasDirty）——原来每次按键都调
        // RimeManager.availableSchemas()（JNI + 列表分配），是打字期间的无谓开销。
        val needSchemas = schemasDirty || uiState.value.schemas.isEmpty()
        val schemasNow = if (needSchemas && RimeManager.isReady()) {
            schemasDirty = false
            RimeManager.availableSchemas()
        } else null
        uiState.update { state ->
            state.copy(
                ready = RimeManager.isReady(),
                schemaName = RimeManager.currentSchema().ifBlank { state.schemaName },
                schemas = schemasNow ?: state.schemas,
                statusMessage = if (RimeManager.isMaintaining()) "正在部署词典，请稍候…" else "",
            )
        }
    }

    /**
     * 轮19.205：**统一上屏闸门** —— AI 条处于编辑态时，所有上屏改投条内 ✓
     * （Rime 提交不走 `KeyAction.CommitText` ✗ 之前只拦菜单 ⇒ 打字进不去条里 ✗）
     */
    private fun commitToTarget(text: String) {
        if (text.isEmpty()) return
        val ai = com.azime.input.core.ai.AiSession
        // 输入目标由会话决定，不依赖 BasicTextField 的点击/焦点回调。
        if (ai.isActive()) {
            ai.editing = true
            ai.insertAtCursor(text)
            com.azime.input.core.diag.Diag.log("AiRoute",
                "target=source chars=${text.length} sourceLength=${ai.edit.text.length}")
            scheduleAiEditTranslate()
            return
        }
        currentInputConnection?.commitText(text, 1)
    }

    /**
     * 轮19.208：AI「确定」统一入口（回车键与 AI 条确定按钮都走这里 ✓）。
     * - 翻译/润色：译文已是 App composing ⇒ finishComposingText 固化 ✓
     * - 续写/对话：执行 AI（边打边跑没有语义 ✗）⇒ 结果 commitText 上屏 ✓
     *
     * 轮19.209：确定**不关闭** AI 条（用户要求 ✓）——继续输入下一段；
     * 关闭只由 ✕（AiCancel）/ 切换输入框负责。
     */
    private suspend fun aiConfirmRun() {
        val ai = com.azime.input.core.ai.AiSession
        val ic = currentInputConnection ?: return
        if (!ai.isActive()) return
        val mode = ai.mode
        val original = ai.edit.text
        when (mode) {
            com.azime.input.core.ai.AiSession.Mode.TRANSLATE,
            com.azime.input.core.ai.AiSession.Mode.POLISH -> {
                if (aiEditJob?.isActive == true) {
                    toast("请等待当前结果")
                    return
                }
                if(ai.result.isBlank() && original.isNotBlank()){toast("暂无可定稿的结果");return}
                runCatching { ic.finishComposingText() }
                ai.edit=androidx.compose.ui.text.input.TextFieldValue("")
                ai.result = ""
            }
            else -> {
                val src = ai.edit.text.ifBlank { ai.inputFrom(ic) }
                if (src.isBlank()) {
                    // 空内容按确定 = 无操作（不关 ✓）
                } else {
                    val revision = aiRevision.incrementAndGet()
                    ai.status = "生成中…"
                    val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.azime.input.core.ai.AiManager.chat(
                            this@AZimeService, ai.systemPrompt(), src, role=if(mode==com.azime.input.core.ai.AiSession.Mode.CHAT) com.azime.input.core.ai.AiManager.F_CHAT else com.azime.input.core.ai.AiManager.F_CONTINUE,
                        )
                    }
                    if (revision != aiRevision.get() || ai.mode != mode ||
                        ai.edit.text != original || currentInputConnection !== ic) return
                    ai.status = ""
                    val out = if (r.ok && r.text.isNotBlank()) r.text else src
                    com.azime.input.core.diag.Diag.log(
                        "AI", "confirm run ${ai.mode} ok=${r.ok} chars=${out.length}",
                    )
                    if (r.ok) {
                        if (ai.mode == com.azime.input.core.ai.AiSession.Mode.CHAT) {
                            // 轮19.210：对话模式 ⇒ 回答写 **composing**（不固化、**不**先 finish——
                            // finish 会把上一条固化留下 ✗），下一次回答 setComposingText **覆盖**
                            // 上一条（用户要求：文本框只保留最新消息 ✓）。
                            runCatching {
                                ic?.beginBatchEdit()
                                ic?.setComposingText(out, 1)
                                ic?.endBatchEdit()
                            }
                        } else {
                            // 续写：接着原文写 ⇒ 先结束可能存在的组合，再固化追加 ✓
                            runCatching { ic?.finishComposingText() }
                            ic?.commitText(out, 1)
                            pushUndo(out)
                        }
                        // 成功 ⇒ 清空条内待命，可继续下一段；失败保留原文可改后再试。
                        ai.edit = androidx.compose.ui.text.input.TextFieldValue("")
                        ai.result = ""
                    } else {
                        toast(r.error)
                    }
                }
            }
        }
    }

    // 轮19.210：嵌入语义澄清——输入码/首选字显示在 AI 条（KeyboardScreen 内嵌预览），
    // 不写 App；App composing 只保留译文（scheduleAiEditTranslate 负责）。

    // ── 轮19.203：AI 条内编辑 ⇒ 防抖重译（600ms ✓ 只译最后状态 ✓）────
    private val aiRevision = java.util.concurrent.atomic.AtomicLong()
    private fun invalidateAi() {
        aiRevision.incrementAndGet()
        aiEditJob?.cancel()
    }
    @Volatile private var aiEditJob: kotlinx.coroutines.Job? = null

    private fun scheduleAiEditTranslate() {
        invalidateAi()
        val ai = com.azime.input.core.ai.AiSession
        val mode = ai.mode
        if (mode != com.azime.input.core.ai.AiSession.Mode.TRANSLATE &&
            mode != com.azime.input.core.ai.AiSession.Mode.POLISH) return
        val revision = aiRevision.get()
        val src = ai.edit.text
        val sys = ai.systemPrompt()
        val ic = currentInputConnection ?: return
        fun valid() = revision == aiRevision.get() && ai.mode == mode &&
            ai.edit.text == src && ai.systemPrompt() == sys && currentInputConnection === ic
        aiEditJob = scope.launch {
            val out = if (src.isBlank()) "" else {
                kotlinx.coroutines.delay(600)
                if (!valid()) return@launch
                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.azime.input.core.ai.AiManager.chat(this@AZimeService, sys, src,role=if(mode==com.azime.input.core.ai.AiSession.Mode.POLISH) com.azime.input.core.ai.AiManager.F_REWRITE else com.azime.input.core.ai.AiManager.F_TRANSLATE)
                }
                if (!valid()) return@launch
                if (!r.ok || r.text.isBlank()) {
                    toast(r.error.ifBlank { "未收到结果，请重试" })
                    return@launch
                }
                ai.normalizePunctuation(r.text, if (ai.reverse) "简体中文" else ai.targetLang)
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (valid() && (out.isNotEmpty() || ai.result.isNotEmpty())) {
                    ai.result = out
                    runCatching { ic.setComposingText(out, 1) }
                }
            }
        }
    }
    companion object {
        /** 轮19.183：当前 IME 实例（供 AI 工具面板读取**选中文本** ✓ 面板没有 IC ✗）。onDestroy 置空 ✓ */
        @Volatile
        var instance: AZimeService? = null

        private const val MAX_TEXT = 100000

        /**
         * 退格时往光标左侧看多少码元 ✓（轮19.145）
         * 取 32 是因为要覆盖：ZWJ 家族 emoji（最多 11 码元）+ 前缀 ✓；不必取更多 ✗（热路径 ✓）
         */
        private const val BACKSPACE_LOOKAHEAD = 32

        /** 轮19.159：翻页 keysym（X11 标准 ✓ 原实现把 PageUp/PageDown 写反了 ✗）。 */
        private const val KEY_PAGE_UP = 0xFF55
        private const val KEY_PAGE_DOWN = 0xFF56

        /** 轮19.159：逐页收集全部候选的页数上限（护栏，防超长候选表卡顿 ✓）。 */
        private const val MAX_COLLECT_PAGES = 40

        /**
         * 「编辑框里带自有表情 token」的 App 包名 ✓（只影响撤回记录的长度估算 ✓，
         * 删除本身轮19.150 起走标准键事件，无需按包名区分 ✓）
         * 微信 `com.tencent.mm` ✓（`[微笑]`）；酷安 `com.coolapk.market` ✓（`[酷安]`）
         */
        private val TOKEN_EMOJI_PKGS = setOf("com.tencent.mm", "com.coolapk.market")

        /** 表情短代码的长度上限（`[` 与 `]` 之间的字符数 ✓，如 `[微笑]`=2 ✓ `[右太极]`=3 ✓） */
        private const val WECHAT_EMOTICON_MAX_NAME = 8
    }
}
