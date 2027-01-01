package com.azime.input.ui.settings

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import com.azime.input.core.keyboard.KeyboardManager as KM
import com.azime.input.ui.keyboard.*
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.math.roundToInt

@Composable private fun Field(title:String,v:Int,lo:Int,hi:Int,set:(Int)->Unit){
    var input by remember { mutableStateOf<String?>(null) }
    XimeSlider(title,v.toString(),v.toFloat(),lo.toFloat()..hi.toFloat(),editValue={input=v.toString()}) { set(it.roundToInt()) }
    if(input!=null){
        val number=input?.toIntOrNull()
        AlertDialog(onDismissRequest={input=null},title={Text(title)},text={OutlinedTextField(input.orEmpty(),{input=it},label={Text("$lo ～ $hi")},singleLine=true)},
            confirmButton={TextButton(enabled=number!=null && number in lo..hi,onClick={number?.let(set);input=null}){Text("确定")}},dismissButton={TextButton(onClick={input=null}){Text("取消")}})
    }
}
@Composable internal fun FloatStudio(padding:PaddingValues,done:()->Unit){
    var name by remember { mutableStateOf(KM.artName().ifBlank{KM.lastArt()}) }
    var enabled by remember { mutableStateOf(KM.artName().isNotBlank() && KM.floatEnabled()) }
    val config=LocalConfiguration.current
    var land by remember { mutableStateOf(config.screenWidthDp>config.screenHeightDp) }
    var data by remember { mutableStateOf(ArtStyle.read()) }
    var page by remember { mutableStateOf(0) }
    val s=ArtStyle(name,land,data)
    fun put(id:String,v:Int){data=data+(s.k(id) to v)}
    @Composable fun field(title:String,id:String,l:Int=0,h:Int=40){Field(title,s[id],l,h){put(id,it)}}
    @Composable fun toggle(title:String,id:String){SettingSwitchRow(title,s.on(id)){put(id,if(it)1 else 0)}}
    @Composable fun color(title:String,id:String){
        var open by remember {mutableStateOf(false)}
        Row(Modifier.fillMaxWidth().clickable{open=true}.padding(vertical=12.dp),verticalAlignment=Alignment.CenterVertically){
            Text(title,Modifier.weight(1f)); Text("#%08X".format(s[id]),fontSize=13.sp)
            Box(Modifier.padding(start=8.dp).size(28.dp).border(1.dp,MaterialTheme.colorScheme.outline).background(Color(s[id])))
        }
        if(open) StudioPalette(title,s,id,{open=false}){put(id,it);open=false}
    }
    val names by produceState(initialValue=emptyList<String>()){value=withContext(Dispatchers.IO){FloatArt.names()}}
    val image=FloatArt.load(name)
    val density=LocalDensity.current
    val words=StudioSample.words
    val notes=StudioSample.notes
    var run by remember {mutableStateOf(0)}
    var phase by remember {mutableStateOf(0)}
    LaunchedEffect(run,name){if(run>0){phase=1;delay(s["wait"].toLong());phase=2;delay(500);phase=0}}
    val cs=MaterialTheme.colorScheme
        Surface(Modifier.fillMaxSize().padding(padding),color=cs.surface){
            Column(Modifier.fillMaxSize().padding(horizontal=16.dp,vertical=4.dp)){
                Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())){
                    Switch(enabled,{enabled=it});Spacer(Modifier.width(6.dp));Text("启用");TextButton(onClick={land=!land}){Text(if(land)"横屏 ▾" else "竖屏 ▾")}
                    TextButton(onClick={done()}){Text("放弃")}
                    Button(onClick={KM.saveStudio(JSONObject(data).toString(),name,enabled);done()}){Text("保存并应用")}
                }
                BoxWithConstraints(Modifier.fillMaxWidth().weight(0.4f).background(cs.surfaceVariant,settingsCardShape()),contentAlignment=Alignment.Center){
                    if(image==null) Text("读取图片中，请检查 Documents/Oime/images/悬浮窗/")
                    else {
                        val sw=if(land) maxOf(config.screenWidthDp,config.screenHeightDp) else minOf(config.screenWidthDp,config.screenHeightDp)
                        val sh=if(land) minOf(config.screenWidthDp,config.screenHeightDp) else maxOf(config.screenWidthDp,config.screenHeightDp)
                        val w=minOf((sw-8).coerceAtLeast(1).dp,with(density){image.width.toDp()}*(s["scale"]/100f),(sh*0.46f*image.width/image.height).dp)
                        val h=w*(image.height.toFloat()/image.width)
                        val ratio=minOf(maxWidth.value/w.value,maxHeight.value/h.value,1f).coerceAtLeast(0.01f)
                        val current by rememberUpdatedState(s)
                        CompositionLocalProvider(LocalDensity provides Density(density.density*ratio,density.fontScale)){
                            Box(Modifier.size(w,h).pointerInput(name,land,w,h){
                                var x=0f;var y=0f
                                detectDragGestures(onDragStart={x=current["left"].toFloat();y=current["top"].toFloat()}){change,delta->
                                    change.consume();x=(x+delta.x*100/size.width.coerceAtLeast(1)).coerceIn(-10f,90f);y=(y+delta.y*100/size.height.coerceAtLeast(1)).coerceIn(0f,90f)
                                    data=data+mapOf(current.k("left") to x.roundToInt(),current.k("top") to y.roundToInt())
                                }
                            }){
                                if(phase!=2) Image(image,null,Modifier.size(w,h),alpha=s["alpha"]/100f)
                                if(phase==0) ArtLine(s,StudioSample.code,words.take(s.count(words.size)),notes,w,h,true,null)
                            }
                        }
                    }
                }
                Text("$name · 拖图中文字定位 · 返回不保存",fontSize=13.sp)
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    listOf("图片位置","窗口显示","编码","候选","注释","序号","换图").forEachIndexed{i,t->OimeChip(page==i,{page=i},{Text(t)})}
                }
                Card(Modifier.fillMaxWidth().weight(0.6f),colors=grayCardColors(),shape=settingsCardShape()){
                key(page,name,land){
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=14.dp,vertical=10.dp)){
                        when(page){
                            0->{
                                LazyRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                    items(names,key={it}){ f->val thumb=FloatArt.load(f,240)
                                        Column(Modifier.width(104.dp).border(1.dp,if(f==name) cs.primary else cs.outlineVariant,RoundedCornerShape(8.dp)).clickable{name=f}.padding(4.dp)){
                                            Box(Modifier.height(50.dp)){if(thumb!=null)Image(thumb,null,Modifier.fillMaxSize())};Text(f.substringBeforeLast('.'),fontSize=13.sp,maxLines=1)
                                        }
                                    }
                                }
                                field("左右 %","left",-10,90);field("上下 %","top",0,90);field("实显上下微调 px（预览不变）","dy",-40,40)
                                field("图片缩放 %（屏幕内）","scale",30,160);field("图片不透明度 %","alpha",0,100)
                                TextButton(onClick={put("left",2);put("top",FloatArt.top(name));put("dy",0)}){Text("恢复此图当前方向位置")}
                            }
                            1->{
                                toggle("候选分离显示（实验）","split");toggle("同步样式到键盘候选栏","sync")
                                field("候选数：−1 当前页全部，0 隐藏","count",-1,20)
                                field("延迟关闭 ms","wait",0,2000);TextButton(onClick={run++}){Text("模拟上屏与延迟隐藏")}
                                Text("窗口定位");listOf("左侧跟随","右侧跟随","左上跟随","右上跟随","固定位置","左下固定","右下固定","左上固定","右上固定").chunked(3).forEachIndexed{row,line->Row{line.forEachIndexed{col,t->val i=row*3+col;OimeChip(s["position"]==i,{put("position",i)},{Text(t,fontSize=13.sp)})}}}
                                field("窗口水平偏移 dp","dx",-400,400);field("窗口垂直偏移 dp","wy",-500,500)
                                Text("打字时拖动图片移动窗口");Row{listOf("禁止","允许","仅一次").forEachIndexed{i,t->OimeChip(s["move"]==i,{put("move",i)},{Text(t)})}}
                            }
                            2->{field("输入码字号 sp","code");color("字母颜色","ink");color("字母背景","paper");toggle("分隔符 ^","sep");color("箭头颜色","arrow");color("箭头背景","arrowBg")}
                            3->{field("候选字号 sp","word");field("文字左间距 px","wordL",0,64);field("文字右间距 px","wordR",0,64);toggle("首选强调","accent");color("普通文字","fg");color("首选文字","first");color("首选背景","bg")}
                            4->{toggle("显示候选注释","comments");field("注释字号 sp","note");field("首选注释字号 sp","firstNote");color("普通注释","hint");color("首选注释","firstHint")}
                            5->{toggle("显示序号","numbers");toggle("序号加英文句点","dot");field("序号缩放 %","numSize",50,130);field("序号垂直偏移 px","rise",-80,80);field("序号左间距 px","numL",0,64);field("序号右间距 px","numR",0,64);toggle("使用自定义颜色","tint");if(s.on("tint"))color("序号颜色","numColor")}
                            6->{toggle("空闲时随机换图","random");field("间隔 A（分钟）","a",1,120);field("间隔 B（分钟）","b",1,120);Text("两值相同时为固定间隔。到期后等待编码和延迟结束再切换。关闭后恢复手选图片。")}
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
    }
}

internal object StudioSample {
    const val code="z"
    val words=listOf("可","可以","可是","可能","可用","可见","可好","可否","可惜")
    val notes=listOf("丁口","kě yǐ","kě shì","kě néng")
}
