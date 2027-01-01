package com.azime.input.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import com.azime.input.core.ai.AiManager as AI
import com.azime.input.core.ai.AiLinks
import com.azime.input.core.keyboard.KeyboardManager as KM
import com.azime.input.core.workshop.*
import com.azime.input.data.model.KeyType
import com.azime.input.ui.keyboard.keyboardColors
import kotlinx.coroutines.*

@Composable private fun DraftView(d:Draft){
    val c=keyboardColors()
    val surface=d.colors["background"]?.let{Color(android.graphics.Color.parseColor(it))}?:c.bg
    val unit=d.options["key_height_dp"]?.toIntOrNull()?:KM.keyHeightDp()
    val gap=d.options["row_gap_dp"]?.toIntOrNull()?:KM.rowGapDp()
    Text("各排键高（竖屏 dp）："+d.layout.rows.joinToString(" / "){"%.1f".format(unit*RowSizing.factor(it))},style=MaterialTheme.typography.bodySmall)
    Column(Modifier.fillMaxWidth().background(surface,RoundedCornerShape(12.dp)).padding(5.dp),verticalArrangement=Arrangement.spacedBy((gap*0.65f).dp)){
        d.layout.rows.forEach{r->Row(Modifier.fillMaxWidth().height((unit*0.65f*RowSizing.factor(r)).dp),horizontalArrangement=Arrangement.spacedBy(3.dp)){
            r.keys.forEach{k->
                val role=when(k.type){KeyType.ENTER->"accent";KeyType.CHARACTER,KeyType.SPACE->"key";else->"function"}
                val bg=(d.colors[Patch.id(k)]?:d.colors[role])?.let{Color(android.graphics.Color.parseColor(it))}?:when(role){"key"->c.keyBg;"accent"->c.accentKeyBg;else->c.funcKeyBg}
                if(k.code=="spacer") Spacer(Modifier.weight(k.width)) else Box(Modifier.weight(k.width).fillMaxHeight().background(bg,RoundedCornerShape(5.dp)),contentAlignment=Alignment.Center){
                    Text(k.label.ifBlank{if(k.code=="space")"空格" else k.code},fontSize=13.sp,maxLines=1,color=d.colors[if(k.type==KeyType.ENTER)"accentText" else "text"]?.let{Color(android.graphics.Color.parseColor(it))}?:if(bg.luminance()>0.18f) Color.Black else Color.White)
                }
            }
        }}
    }
}
@Composable internal fun WorkshopScreen(padding:PaddingValues,settings:()->Unit){
    val ctx=LocalContext.current;val scope=rememberCoroutineScope()
    var base by remember{mutableStateOf(KM.mainLayout())}
    var checkpoint by remember{mutableStateOf(KM.checkpointTime(ctx))}
    var generation by remember{mutableStateOf(0)}
    val origin=remember(base,generation){Draft(base,KM.workshopColors(base.name))}
    var history by remember(base,generation){mutableStateOf(listOf(origin))};var index by remember(base,generation){mutableStateOf(0)}
    val draft=history[index];var before by remember{mutableStateOf(false)}
    var instruction by remember{mutableStateOf("")};var ref by remember{mutableStateOf("")};var note by remember{mutableStateOf("先试离线示例，或描述想改的键位。")}
    var busy by remember{mutableStateOf(false)};var dialog by remember{mutableStateOf("")};var job by remember{mutableStateOf<Job?>(null)}
    val link=remember { AiLinks.resolve(ctx,AiLinks.STUDIO) };val channel=link?.name?:"未配置";val model=link?.model.orEmpty()
    var turns by remember { mutableStateOf(emptyList<Pair<String,String>>()) }
    var expanded by remember {mutableStateOf(false)}
    fun accept(raw:String):Boolean {
        var accepted=false
        runCatching{Patch.apply(draft,raw)}.onSuccess{next->
            accepted=true
            if(next.layout==draft.layout && next.colors==draft.colors && next.options==draft.options) note=next.report.ifBlank{"未产生变化"}
            else {history=history.take(index+1).takeLast(20)+next;index=history.lastIndex;before=false;note=next.report.ifBlank{"草稿已更新"}}
        }.onFailure{note="未修改：${it.message?.take(120)}"}
        return accepted
    }
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->if(uri!=null){
        busy=true;scope.launch{try{
            ref=withContext(Dispatchers.IO){ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use{r->
                val b=CharArray(24001);var n=0;while(n<b.size){val m=r.read(b,n,b.size-n);if(m<=0)break;n+=m};require(n in 1..24000);String(b,0,n).also{require('\u0000' !in it && '\uFFFD' !in it)}
            }};note="已载入本地，尚未发送。请删去无关内容及隐私信息。"
        }catch(e:Exception){note="读取失败，请粘贴 24000 字符以内的 UTF-8 配置片段"}finally{busy=false}}
    }}
    val valid=Patch.valid(base)
    Column(Modifier.padding(padding).fillMaxSize().padding(horizontal=14.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
        Row(Modifier.horizontalScroll(rememberScrollState())){
            TextButton(enabled=!busy,onClick={dialog="保存还原点"}){Text("保存现有配置")}
            TextButton(enabled=!busy && checkpoint>0,onClick={dialog="还原"}){Text("一键还原")}
        }
        Text(if(checkpoint==0L)"未设还原点 · 建议测试前保存" else "还原点："+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(checkpoint)),style=MaterialTheme.typography.bodySmall)
        Text("${base.name}  /  ${if(before)"应用前" else "草稿 $index"}",style=MaterialTheme.typography.titleMedium)
        if(valid){
            val shown=if(before)origin else draft
            DraftView(shown)
            Text(Patch.mapping(shown.layout),style=MaterialTheme.typography.bodySmall)
        }else Text("当前布局含未知或重复发码，暂不能作为基底。请先切换到内置字母键盘，再发送目标配置。")
        Row(Modifier.horizontalScroll(rememberScrollState())){
            TextButton(onClick={before=!before}){Text(if(before)"看草稿" else "看原版")}
            TextButton(enabled=!busy && index>0,onClick={index--;before=false;note=history[index].report}){Text("撤销")}
            TextButton(enabled=!busy && index<history.lastIndex,onClick={index++;before=false;note=history[index].report}){Text("重做")}
            TextButton(enabled=!busy && valid,onClick={accept(Patch.compactDemo)}){Text("17 键示例")}
            TextButton(enabled=!busy && valid,onClick={accept(Patch.spaceDemo)}){Text("空格长按切中英")}
            TextButton(enabled=!busy && valid,onClick={accept(Patch.demo)}){Text("离线示例：QP 下移")}
        }
        Row(Modifier.horizontalScroll(rememberScrollState())){
            TextButton(enabled=!busy && valid,onClick={accept("""{"heightScale":0.75}""")}){Text("全排键高 −25%")}
            TextButton(enabled=turns.isNotEmpty(),onClick={expanded=!expanded}){Text(if(expanded)"收起对话" else "连续对话 · ${turns.size}/8")}
            TextButton(enabled=!busy && turns.isNotEmpty(),onClick={turns=emptyList();expanded=false;note="对话已清空，保留当前草稿"}){Text("清空对话")}
        }
        if(expanded)turns.forEach{(q,a)->Text("我：$q",style=MaterialTheme.typography.bodyMedium);Text("工坊：$a",style=MaterialTheme.typography.bodySmall)}
        Text(note,color=MaterialTheme.colorScheme.primary)
        OutlinedTextField(instruction,{if(it.length<=2000)instruction=it},enabled=!busy,label={Text("描述修改，或说明如何移植")},placeholder={Text("把 Q、P 移到第二排两侧，回车改蓝色")},modifier=Modifier.fillMaxWidth(),minLines=2,maxLines=5)
        OutlinedTextField(ref,{if(it.length<=24000)ref=it},enabled=!busy,label={Text("可选：粘贴其他输入法配置 · ${ref.length}/24000")},modifier=Modifier.fillMaxWidth(),maxLines=7)
        Row(Modifier.horizontalScroll(rememberScrollState())){
            TextButton(enabled=!busy,onClick={pick.launch(arrayOf("*/*"))}){Text("选一个文本文件")}
            TextButton(enabled=!busy,onClick={ref=""}){Text("清空附件")}
            TextButton(enabled=!busy,onClick=settings){Text("AI 设置")}
        }
        Text("$channel · ${model.ifBlank{"默认模型"}}\n支持自由增删字母键、合并键帽与单码映射、数字行、功能键手势、键帽、气泡、单键配色与全局键盘参数。未应用草稿离开即丢弃。",style=MaterialTheme.typography.bodySmall)
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Button(enabled=!busy && valid && (instruction.isNotBlank()||ref.isNotBlank()),onClick={if(link?.ready()!=true)note="请先配置 AI 服务商与模型" else dialog="发送"}){Text("发送给 AI")}
            OutlinedButton(enabled=!busy && index>0 && !before,onClick={dialog="应用"}){Text("另存并应用")}
            if(job!=null) TextButton(onClick={job?.cancel();job=null;busy=false;note="已停止接收本轮结果"}){Text("取消")}
        }
        if(KM.isWorkshop()) TextButton(enabled=!busy,onClick={dialog="恢复"}){Text("恢复上一个布局和配色")}
        Spacer(Modifier.height(30.dp))
    }
    if(dialog.isNotEmpty()){
        val op=dialog
        val payload=if(op=="发送")Patch.request(draft,instruction.ifBlank{"将提供的配置中可兼容的布局、配色和手势转换为当前键盘的补丁，说明无法迁移项。"},ref) else ""
        AlertDialog(onDismissRequest={dialog=""},title={Text(when(op){"发送"->"发送至 $channel · $model？";"应用"->"切换到新布局？";"保存还原点"->"保存当前生效配置？";"还原"->"回到手动还原点？";else->"恢复上一布局？"})},text={
            Column(Modifier.verticalScroll(rememberScrollState())){
                if(op=="发送"){Text("下方内容和固定补丁协议将发送给模型。请检查并移除个人信息、密钥与私人短语。会附带下列历史对话；附件原文只在参考框非空时发送。追问期间保留参考框，可手动清空。")
                    turns.forEach{(q,a)->Text("我：$q\n工坊：$a",fontSize=13.sp)}
                    Text(payload,fontSize=13.sp)} else if(op=="应用"){Text("保留原布局，另存为独立副本。可在工坊恢复。\n${Patch.mapping(draft.layout)}")
                    history.drop(1).take(index).forEach{Text(it.report)}}else if(op=="保存还原点")Text("保存当前生效的主键盘、工坊配色及可编辑键盘参数，覆盖旧还原点。不保存草稿、API、词库或输入内容。")
                else if(op=="还原")Text("恢复保存时的键盘和参数并清空草稿。已生成的副本不会被删除。")
                else Text("撤销上次布局和全局键盘参数。当前副本仍保留。")
            }
        },dismissButton={TextButton(onClick={dialog=""}){Text("取消")}},confirmButton={TextButton(onClick={dialog=""
            if(op=="发送"){
                busy=true;note="正在生成补丁…";job=scope.launch{
                    try{val res=withContext(Dispatchers.IO){AI.request(requireNotNull(link),Patch.system,payload,turns=turns)};ensureActive()
                        if(!res.ok)note=res.error.take(120) else if(KM.mainLayout()!=base)note="原键盘已变化，请重新进入" else {
                            val raw=res.text.trim()
                            val prior=draft
                            val ok=if(!raw.startsWith("{") && !raw.startsWith("```") && !raw.contains("{ ") && raw.length<=800 && (raw.contains("？")||raw.contains("?"))){note="AI：$raw";true}else accept(raw)
                            if(ok){
                                val asked=instruction.ifBlank{"按我提供的配置移植可兼容项"}
                                turns=(turns+(asked to note.takeLast(1000))).takeLast(8)
                                if(history[index]!=prior)ref=""
                                instruction=""
                            }
                        }
                    }finally{if(isActive){busy=false;job=null}}
                }
            }else{
                busy=true;scope.launch{try{withContext(Dispatchers.IO){when(op){"应用"->KM.installWorkshop(base,draft);"保存还原点"->KM.checkpointSave(ctx);"还原"->KM.checkpointRestore(ctx);else->KM.restoreWorkshop()}}
                    if(op=="保存还原点"){checkpoint=KM.checkpointTime(ctx);note="已保存当前生效配置，后续测试不会覆盖此还原点"}
                    else{if(op!="应用")turns=emptyList();base=KM.mainLayout();generation++;before=false;note="已切换至 ${base.name}"}}catch(e:Exception){note="未切换：${e.message}"}finally{busy=false}}
            }
        }){Text("确认$op")}})
    }
}
