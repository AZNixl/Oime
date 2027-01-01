package com.azime.input.ui.editor

import androidx.activity.enableEdgeToEdge
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.azime.input.core.keyboard.KeyboardManager
import com.azime.input.data.model.Key
import com.azime.input.data.model.KeyboardLayout
import com.azime.input.data.model.KeyboardRow
import com.azime.input.data.model.KeyType

/**
 * 键盘布局编辑器 v2 —— 可视化操作：
 *
 * - 布局列表（内置 + 自定义）：启用 / 复制副本 / 编辑 / 删除；
 * - 网格编辑器：等比还原按键宽度，点击任意按键弹出属性对话框
 *   （标签 / code / 宽度 / 长按 / 四向滑动 / 右上角提示），支持增删键、增删行；
 * - 动作取值用**内置功能键值**（对齐 RIME 命名）或字面文本；`preset_keys` 预设表已移除。
 */
class KeyboardEditorActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 轮19.10：状态栏沉浸（与设置页一致，edge-to-edge）
        enableEdgeToEdge()
        setContent {
            com.azime.input.ui.theme.OimeTheme {
                KeyboardEditorScreen(onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeyboardEditorScreen(onBack: () -> Unit) {
    var version by remember { mutableStateOf(0) }
    var editingLayout by remember(version) { mutableStateOf<KeyboardLayout?>(null) }
    var pendingDelete by remember { mutableStateOf<String?>(null) }

    if (editingLayout == null) {
        LayoutListScreen(
            version = version,
            onBack = onBack,
            onEdit = { name -> editingLayout = KeyboardManager.loadLayout(name) },
            onNew = {
                editingLayout = KeyboardLayout(
                    name = "layout_${System.currentTimeMillis() / 1000 % 100000}",
                    rows = listOf(
                        KeyboardRow(listOf(Key("A", "a"), Key("B", "b"), Key("C", "c"))),
                    ),
                )
            },
            onDelete = { name -> pendingDelete = name },
        )
    } else {
        // 轮19.54：lambda 里拿不到 Activity 上下文，先在 composable 作用域取好
        val ctx = androidx.compose.ui.platform.LocalContext.current
        GridEditorScreen(
            initial = editingLayout!!,
            onDone = { saved ->
                if (saved != null) {
                    KeyboardManager.saveLayout(saved)
                    KeyboardManager.setActiveMain(saved.name)
                    // 轮19.54：保存即热重载（键盘会立刻读取新布局，无需重开输入法）
                    android.widget.Toast.makeText(
                        ctx, "已保存并热重载", android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
                editingLayout = null
                version++
            },
        )
    }

    pendingDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除布局") },
            text = { Text("确定删除「$name」吗？") },
            confirmButton = {
                TextButton(onClick = {
                    KeyboardManager.deleteLayout(name)
                    pendingDelete = null
                    version++
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
        )
    }
}

// ── 布局列表 ─────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LayoutListScreen(
    version: Int,
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
    onNew: () -> Unit,
    onDelete: (String) -> Unit,
) {
    // 轮19.43：内置布局列表（含新增九键/十四键/十七键）
    val builtins = remember(version) {
        com.azime.input.core.keyboard.KeyboardManager.builtinLayoutNames()
    }
    val customs = remember(version) { KeyboardManager.customLayoutNames() }
    var active by remember(version) { mutableStateOf(KeyboardManager.activeMainName()) }
    // 轮19.157：**默认主键盘**下拉数据（26键 / 九宫格 / 十四键，默认 26键 ✓）
    val mainChoices = remember(version) {
        listOf("qwerty", "t9", "key14").map { it to KeyboardManager.builtinDisplayName(it) }
    }
    var ddExpanded by remember { mutableStateOf(false) }

    fun activate(name: String) {
        KeyboardManager.setActiveMain(name)
        active = name
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("键盘布局编辑器") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 轮19.157：**默认主键盘**下拉 ✓（26键 / 九宫格 / 十四键，默认 26键 ✓）
            // 放在「内置布局」上方 ✓；选择即激活该主键盘（= 下次弹键盘用哪个 ✓）
            item {
                Column {
                    Text("默认主键盘", style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp))
                    Box {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { ddExpanded = true }
                                .border(0.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp))
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                mainChoices.firstOrNull { it.first == active }?.second ?: active,
                                modifier = Modifier.weight(1f),
                            )
                            Text("▾", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        DropdownMenu(expanded = ddExpanded, onDismissRequest = { ddExpanded = false }) {
                            mainChoices.forEach { (n, l) ->
                                DropdownMenuItem(
                                    text = { Text(l) },
                                    onClick = { activate(n); ddExpanded = false },
                                )
                            }
                        }
                    }
                }
            }
            item {
                Text("内置布局", style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp))
            }
            // 轮19.157：内置布局分两个方块 —— **主键盘**（26键 / 九宫格 / 十四键，顺序固定 ✓）
            // 与 **专用页键盘**（符号 / 数字，保持不动 ✓）
            val mainBuiltins = builtins.filter { it in KeyboardManager.mainBuiltinNames() }
            val pageBuiltins = builtins.filter { it !in KeyboardManager.mainBuiltinNames() }
            item {
                Text("主键盘", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp))
            }
            items(mainBuiltins, key = { "builtin:$it" }) { name ->
                LayoutCard(
                    name = name,
                    display = KeyboardManager.builtinDisplayName(name),
                    subtitle = when {
                        active == name -> "使用中"
                        else -> "内置 · 可复制副本编辑"
                    },
                    active = active == name,
                    custom = false,
                    onActivate = { activate(name) },
                    onEdit = { onEdit(name) },
                    onDelete = null,
                )
            }
            item {
                Text("专用页键盘", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp))
            }
            items(pageBuiltins, key = { "builtin-page:$it" }) { name ->
                // symbols/numpad 为专用页布局（专用渲染），不可激活为主键盘
                LayoutCard(
                    name = name,
                    display = KeyboardManager.builtinDisplayName(name),
                    subtitle = "内置 · 专用页布局（✏ 编辑）",
                    active = false,
                    custom = false,
                    onActivate = {},
                    onEdit = { onEdit(name) },
                    onDelete = null,
                )
            }
            if (customs.isNotEmpty()) {
                item {
                    Text("自定义布局", style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp))
                }
                items(customs, key = { "custom:$it" }) { name ->
                    // 与专用页同名的自定义副本（如 numpad）不可激活为主键盘
                    val assignable = name !in KeyboardManager.ReservedPageNames
                    LayoutCard(
                        name = name,
                        subtitle = when {
                            active == name -> "使用中"
                            !assignable -> "专用页副本 · 不参与主键盘"
                            else -> "自定义"
                        },
                        active = active == name,
                        custom = true,
                        onActivate = { if (assignable) activate(name) },
                        onEdit = { onEdit(name) },
                        onDelete = { onDelete(name) },
                    )
                }
            }
            item { Spacer(Modifier.height(80.dp)) }
        }
    }
}

@Composable
private fun LayoutCard(
    name: String,
    subtitle: String,
    active: Boolean,
    custom: Boolean,
    onActivate: () -> Unit,
    onEdit: () -> Unit,
    onDelete: (() -> Unit)?,
    display: String = name,   // 轮19.157：显示名（qwerty→26键 / t9→九宫格 / key14→十四键 ✓）
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (active) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surface,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onActivate)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                // 轮19.50：选中行底色是强调色 ⇒ 文字/图标必须用 on 色，否则"黑压黑/蓝压蓝"看不见
                Text(
                    display,
                    fontWeight = FontWeight.SemiBold,
                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurface,
                )
                Text(subtitle, fontSize = 12.sp,
                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onEdit) {
                Icon(
                    Icons.Default.Edit, contentDescription = "编辑",
                    // 轮19.50：选中行的铅笔原来用 primary（蓝）压在强调色底上 ⇒ 看不见
                    tint = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.primary,
                )
            }
            if (custom && onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

// ── 网格编辑器 ───────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GridEditorScreen(initial: KeyboardLayout, onDone: (KeyboardLayout?) -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf(initial.name) }
    var rows by remember { mutableStateOf(initial.rows.map { it.keys }) }
    var editing by remember { mutableStateOf<Pair<Int, Int>?>(null) } // row, col
    // 反馈轮16：显示模式切换（三个按钮）—— 0=多行（默认） 1=横向一排 2=紧凑多行
    var displayMode by remember {
        mutableStateOf(
            context.getSharedPreferences("kb_editor_prefs", android.content.Context.MODE_PRIVATE)
                .getInt("display_mode", 0)
        )
    }
    fun setDisplayMode(m: Int) {
        displayMode = m
        context.getSharedPreferences("kb_editor_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putInt("display_mode", m).apply()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("编辑：${initial.name}") },
                navigationIcon = {
                    IconButton(onClick = { onDone(null) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(onClick = {
                        onDone(initial.copy(name = name, rows = rows.map { KeyboardRow(it) }))
                    }) { Text("保存", fontWeight = FontWeight.Bold) }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("布局名") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            // 九宫格专用：滑键符号带自定义（空格分隔；留空 = 内置默认）
            // 轮19.158：**t9 主键盘同样可用** ✓（滑键符号带全局共用一份 ✓ 用户要求 ✓）
            if (initial.name == "numpad" || initial.name == "t9") {
                var sliderRaw by remember { mutableStateOf(
                    com.azime.input.core.keyboard.KeyboardManager.sliderSymbolsRaw()
                ) }
                OutlinedTextField(
                    value = sliderRaw,
                    onValueChange = {
                        sliderRaw = it
                        com.azime.input.core.keyboard.KeyboardManager.setSliderSymbols(it)
                    },
                    label = { Text("滑键符号（空格分隔）") },
                    placeholder = { Text("例：！ @ 。 、 ？") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "左列三行高滑键的符号带；留空 = 内置默认符号。滑动选择-松手上屏。",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "点击按键编辑属性（长按 / 四向滑动 / 右上角提示）；动作值用内置功能键值（见下方清单）。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 反馈轮16：显示模式切换（三个按钮，选择持久化到 kb_editor_prefs）
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(0 to "多行", 1 to "横向一排", 2 to "紧凑").forEach { (m, label) ->
                    FilterChip(
                        selected = displayMode == m,
                        onClick = { setDisplayMode(m) },
                        label = { Text(label) },
                    )
                }
            }
            Text(
                when (displayMode) {
                    1 -> "横向一排：所有按键拼成一行横向滚动，点按编辑"
                    2 -> "紧凑：压低行高，一屏纵览更多行"
                    else -> "多行：按宽度权重还原键盘排布"
                },
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (displayMode == 1) {
                // 横向一排：全部按键按行序拼成一行，横向滚动查看与编辑
                val flat = rows.flatMapIndexed { r, keys ->
                    keys.mapIndexed { c, k -> Triple(r, c, k) }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    flat.forEach { (r, c, key) ->
                        EditorKeyCell(key = key, compact = false) { editing = r to c }
                    }
                }
            } else {
                // 多行（默认）/ 紧凑：按行渲染，宽度权重还原排布
                val baseH = if (displayMode == 2) 30.dp else 52.dp
                rows.forEachIndexed { r, keys ->
                    // 行高 = 基准行高 × 行内最大 height 系数
                    val rowH = baseH * (keys.maxOfOrNull { if(it.code=="spacer") 0f else it.height.coerceIn(0.5f, 2f) }?.takeIf{it>0f} ?: 1f)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(rowH),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        keys.forEachIndexed { col, key ->
                            Box(
                                modifier = Modifier
                                    .weight(key.width)
                                    .fillMaxSize()
                                    .background(
                                        MaterialTheme.colorScheme.surfaceVariant,
                                        RoundedCornerShape(8.dp),
                                    )
                                    .border(
                                        1.dp,
                                        MaterialTheme.colorScheme.outlineVariant,
                                        RoundedCornerShape(8.dp),
                                    )
                                    .clickable { editing = r to col },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    key.label,
                                    fontSize = if (displayMode == 2) 12.sp else 16.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (key.longClick != null || key.swipeUp != null) {
                                    Text(
                                        "·",
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(3.dp),
                                    )
                                }
                            }
                        }
                        // 行尾：加键
                        Box(
                            modifier = Modifier
                                .width(36.dp)
                                .fillMaxSize()
                                .clickable {
                                    rows = rows.toMutableList().also { list ->
                                        list[r] = keys + Key("新键", "x")
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("+", fontSize = 20.sp, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    rows = rows + listOf(listOf(Key("A", "a"), Key("B", "b"), Key("C", "c")))
                }) { Text("＋ 添加一行") }
                if (rows.size > 1) {
                    OutlinedButton(onClick = {
                        rows = rows.dropLast(1)
                    }) { Text("删除最后一行") }
                }
            }
        }
    }

    editing?.let { (r, col) ->
        val key = rows[r][col]
        KeyEditDialog(
            key = key,
            onDismiss = { editing = null },
            onDelete = {
                rows = rows.toMutableList().also { list ->
                    val remaining = list[r].toMutableList().also { it.removeAt(col) }
                    if (remaining.isEmpty()) list.removeAt(r) else list[r] = remaining
                }
                editing = null
            },
            onSave = { updated ->
                rows = rows.toMutableList().also { list ->
                    list[r] = list[r].toMutableList().also { it[col] = updated }
                }
                editing = null
            },
        )
    }
}

/** 横向一排显示模式下的单键格子（固定尺寸，横向滚动）。 */
@Composable
private fun EditorKeyCell(key: Key, compact: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .width(if (compact) 56.dp else 64.dp)
            .height(if (compact) 40.dp else 52.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            key.label,
            fontSize = if (compact) 12.sp else 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (key.longClick != null || key.swipeUp != null) {
            Text(
                "·",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp),
            )
        }
    }
}

@Composable
private fun KeyEditDialog(
    key: Key,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onSave: (Key) -> Unit,
) {
    var label by remember { mutableStateOf(key.label) }
    var code by remember { mutableStateOf(key.code) }
    var widthText by remember { mutableStateOf(key.width.toString()) }
    var heightText by remember { mutableStateOf(key.height.toString()) }
    // 轮19.158：**字段显示"有效值"** ✓（编辑器与打字时长按看到的一致 ✓ 用户要求同步 ✓）：
    // - 键上标记使用内置表（longPressBuiltin != false）→ 显示内置默认（26 键字母键 ✓）
    // - 键上已有显式 longClick → 显示它 ✓
    // - 都没有 → 显示空 ✓
    // 保存三态落库：留空 = 显式无长按（不再回落内置 ✓）；与内置一致 = 保持内置（中英变体保留 ✓）；
    // 改写 = 自定义 ✓
    val builtinJoin = com.azime.input.data.keyboard
        .longPressSymbolsFor(key.code, ascii = false).joinToString(" ")
    var longClick by remember {
        mutableStateOf(
            key.longClick?.takeIf { it.isNotBlank() }
                ?: (if (key.longPressBuiltin != false) builtinJoin else ""),
        )
    }
    // 保存时判定：字段是否与内置默认一致（一致 ⇒ 保持内置回落 ✓ 不烘焙 ✓）
    val keepBuiltinOnSave: (String) -> Boolean = { input ->
        key.longPressBuiltin != false && key.longClick.isNullOrBlank() && input == builtinJoin
    }
    var swipeUp by remember { mutableStateOf(key.swipeUp ?: "") }
    var swipeDown by remember { mutableStateOf(key.swipeDown ?: "") }
    var swipeLeft by remember { mutableStateOf(key.swipeLeft ?: "") }
    var swipeRight by remember { mutableStateOf(key.swipeRight ?: "") }
    var hint by remember { mutableStateOf(key.hint ?: "") }
    // 轮19.19：长按气泡的符号列表（空格分隔）——非空时覆盖内置映射
    // 轮19.24：长按动作/符号合并——编辑端口径统一走 longClick，保存时同步写入 popup

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑按键") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = label, onValueChange = { label = it },
                        label = { Text("标签") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = code, onValueChange = { code = it },
                        label = { Text("code") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = widthText, onValueChange = { widthText = it },
                        label = { Text("宽度（份数）") },
                        singleLine = true, modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = heightText, onValueChange = { heightText = it },
                        label = { Text("高度（系数）") },
                        singleLine = true, modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = longClick, onValueChange = { longClick = it },
                    label = { Text("长按动作") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = swipeUp, onValueChange = { swipeUp = it },
                        label = { Text("上滑") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = swipeDown, onValueChange = { swipeDown = it },
                        label = { Text("下滑") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = swipeLeft, onValueChange = { swipeLeft = it },
                        label = { Text("左滑") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = swipeRight, onValueChange = { swipeRight = it },
                        label = { Text("右滑") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }


                // 轮19.52：说明文字太长占空间 ⇒ 改为一行提示 + 点「动作说明」看完整清单
                var showActionHelp by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "动作值可用内置功能键值，或直接写文本。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { showActionHelp = true }) { Text("动作说明", fontSize = 12.sp) }
                }
                if (showActionHelp) {
                    AlertDialog(
                        onDismissRequest = { showActionHelp = false },
                        title = { Text("动作说明") },
                        text = {
                            androidx.compose.foundation.rememberScrollState().let { _ ->
                                Column(
                                    modifier = Modifier
                                        .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                                ) {
                                    Text(
                                        BUILTIN_ACTIONS_HELP,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showActionHelp = false }) { Text("知道了") }
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val width = widthText.toFloatOrNull()?.coerceIn(0.5f, 10f) ?: key.width
                val height = heightText.toFloatOrNull()?.coerceIn(0.5f, 2f) ?: key.height
                onSave(
                    key.copy(
                        label = label.ifBlank { key.label },
                        code = code.ifBlank { key.code },
                        width = width,
                        height = height,
                        type = key.type,
                        // 轮19.158：**长按三态落库** ✓
                        longClick = longClick.ifBlank { null },
                        longPressBuiltin = if (keepBuiltinOnSave(longClick.trim())) true else false,
                        swipeUp = swipeUp.ifBlank { null },
                        swipeDown = swipeDown.ifBlank { null },
                        swipeLeft = swipeLeft.ifBlank { null },
                        swipeRight = swipeRight.ifBlank { null },
                        // 轮19.25：编辑器不再暴露「右上角提示」字段（键面只保留长按动作的提示）
                        hint = key.hint,
                        // 轮19.24：长按动作与长按符号**合二为一**——同一个字段：
                        // 单个动作/符号 → 直接执行；空格分隔多个 → 长按气泡多选
                        popup = if (keepBuiltinOnSave(longClick.trim())) emptyList()
                        else longClick.split(' ').map { it.trim() }.filter { it.isNotEmpty() },
                    )
                )
            }) { Text("保存") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) {
                    Text("删除按键", color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = onDismiss) {
                    Text("取消")
                }
            }
        },
    )
}


/**
 * 轮19.43：**内置功能键值清单**（对齐 RIME 内置功能命名）。
 * 已去除「预设置（preset_keys）」功能——动作只认这里的键值或字面文本。
 */
private val BUILTIN_ACTIONS_HELP = """
动作可用（内置功能键值，大小写 / 下划线 / 连字符均容错）：

【编辑】select_all 全选 · cut 剪切 · copy 复制 · paste 粘贴 · undo 撤销 · delete_all 清空
【上屏】newline（=return/enter）换行 · space 空格 · tab 制表符 · backspace 退格 · delete 删除
【时间】Date 日期（2026-09-18）· Time 时间（08:30）· ChineseDate 农历（二〇二六年八月廿八）
        RepeatCommit 重复上一次上屏的内容
【中英】toggle_ascii（=ascii_mode）切换中英 · caps_lock 大写锁定 · shift 临时大写
【光标】left / right / up / down / home / end
【翻页】prior（=page_up）上一页 · next（=page_down）下一页
【组合】esc（=escape）清空输入码 · clear 同上
【页面】page:main 主键盘 · page:symbols 符号 · page:numpad 数字 · page:emoji 表情
【内置】deploy 部署 · switch_ime 切换输入法 · clipboard 剪贴板 · menu ○ 菜单
【手写】handwriting（=handwrite / hand_write）**打开手写板** —— 写在一个按键上即可唤出 ✓
        · 手写板覆盖主键盘区，可在上面书写（识别将在手写模型就绪后接入 ✓）
        · 也可把「手写」放进工具栏：○ 菜单 → 定制工具栏 → 勾选「手写」✓

—— 成对符号（上屏后光标停在中间）——
写为  （）{Left}   或   (){Left}
· {Left} 表示「上屏后光标左移一位」，{Right} 为右移一位
· 例：K 键长按默认就是成对括号，上屏后光标自动落在括号中间
· 多个符号用空格分隔 ⇒ 长按弹出气泡（气泡内左右滑动选择）

其它写法按**字面文本**上屏。
""".trimIndent()
