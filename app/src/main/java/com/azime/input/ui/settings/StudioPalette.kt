package com.azime.input.ui.settings

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.azime.input.ui.keyboard.ArtLine
import com.azime.input.ui.keyboard.ArtStyle
import com.azime.input.ui.keyboard.ArtWord
import com.azime.input.ui.keyboard.FloatArt
import kotlin.math.roundToInt

private fun Modifier.trackColor(set:(Float,Float)->Unit) = pointerInput(Unit) {
    awaitPointerEventScope {
        while(true){
            val change=awaitPointerEvent().changes.firstOrNull() ?: continue
            if(change.pressed){
                change.consume()
                set((change.position.x/size.width.coerceAtLeast(1)).coerceIn(0f,1f),
                    (change.position.y/size.height.coerceAtLeast(1)).coerceIn(0f,1f))
            }
        }
    }
}

@Composable private fun SwatchPreview(style:ArtStyle,id:String){
    val image=FloatArt.load(style.file)
    val density=LocalDensity.current
    val config=LocalConfiguration.current
    // Reveal a disabled target only in this sample, without changing the saved switches.
    val changes=when(id){
        "arrow","arrowBg" -> mapOf(style.k("sep") to 1)
        "ink","paper" -> mapOf(style.k("code") to style["code"].coerceAtLeast(12))
        "first","bg" -> mapOf(style.k("accent") to 1)
        "hint","firstHint" -> mapOf(style.k("comments") to 1,style.k("note") to style["note"].coerceAtLeast(10),style.k("firstNote") to style["firstNote"].coerceAtLeast(10))
        else -> emptyMap()
    }
    val sample=ArtStyle(style.file,style.land,style.values+changes)
    val words=StudioSample.words.take(sample.count(StudioSample.words.size))
    val hints=StudioSample.notes
    if(image!=null) BoxWithConstraints(Modifier.fillMaxWidth().height(92.dp),contentAlignment=Alignment.Center){
        val sw=if(style.land) maxOf(config.screenWidthDp,config.screenHeightDp) else minOf(config.screenWidthDp,config.screenHeightDp)
        val sh=if(style.land) minOf(config.screenWidthDp,config.screenHeightDp) else maxOf(config.screenWidthDp,config.screenHeightDp)
        val w=minOf((sw-8).coerceAtLeast(1).dp,with(density){image.width.toDp()}*(style["scale"]/100f),(sh*0.46f*image.width/image.height).dp)
        val h=w*(image.height.toFloat()/image.width)
        val ratio=minOf(maxWidth.value/w.value,maxHeight.value/h.value,1f).coerceAtLeast(0.01f)
        CompositionLocalProvider(LocalDensity provides Density(density.density*ratio,density.fontScale)){
            Box(Modifier.size(w,h)){
                Image(image,null,Modifier.fillMaxSize(),alpha=style["alpha"]/100f)
                ArtLine(sample,StudioSample.code,words,hints,w,h,true,null)
            }
        }
    }
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).horizontalScroll(rememberScrollState()).padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
        StudioSample.words.take(3).forEachIndexed{i,t->ArtWord(sample,i,t,hints[i])}
    }
}

@Composable internal fun StudioPalette(title:String,style:ArtStyle,id:String,dismiss:()->Unit,confirm:(Int)->Unit){
    val initial=style[id]
    val hsv=remember{FloatArray(3).also{android.graphics.Color.colorToHSV(initial,it)}}
    var hue by remember{mutableStateOf(hsv[0])};var sat by remember{mutableStateOf(hsv[1])};var value by remember{mutableStateOf(hsv[2])}
    var opacity by remember{mutableStateOf((initial ushr 24)/255f)}
    var hex by remember{mutableStateOf("")};var error by remember{mutableStateOf(false)}
    fun rgb(h:Float,s:Float,v:Float,a:Int=255)=android.graphics.Color.HSVToColor(a,floatArrayOf(h.coerceIn(0f,359.999f),s,v))
    val selected=rgb(hue,sat,value,(opacity*255).roundToInt())
    fun parse():Int? {
        val raw=hex.trim().removePrefix("#").removePrefix("0x").removePrefix("0X")
        if(!raw.matches(Regex("[0-9a-fA-F]{6}([0-9a-fA-F]{2})?"))) {error=true;return null}
        return raw.toLong(16).toInt() or if(raw.length==6) 0xff000000.toInt() else 0
    }
    val cs=MaterialTheme.colorScheme
    val rainbow=remember{(0..6).map{Color(rgb(it*60f,1f,1f))}}
    Dialog(onDismissRequest=dismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.fillMaxWidth(0.95f).widthIn(max=540.dp).imePadding().padding(vertical=10.dp),shape=settingsCardShape(),color=cs.surface){
            Column(Modifier.padding(horizontal=14.dp,vertical=8.dp)){
                Text(title,style=MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState())){
                    SwatchPreview(ArtStyle(style.file,style.land,style.values+(style.k(id) to selected)),id)
                    Row(Modifier.fillMaxWidth().height((LocalConfiguration.current.screenHeightDp*0.28f).coerceIn(145f,290f).dp)){
                        Canvas(Modifier.weight(1f).fillMaxHeight().trackColor{x,y->sat=x;value=1f-y;hex="";error=false}){
                            drawRect(Brush.horizontalGradient(listOf(Color.White,Color(rgb(hue,1f,1f)))))
                            drawRect(Brush.verticalGradient(listOf(Color.Transparent,Color.Black)))
                            val p=Offset(size.width*sat,size.height*(1-value))
                            drawCircle(Color.Black,8.dp.toPx(),p,style=Stroke(3.dp.toPx()))
                            drawCircle(Color.White,8.dp.toPx(),p,style=Stroke(1.8.dp.toPx()))
                        }
                        Spacer(Modifier.width(10.dp))
                        Canvas(Modifier.width(30.dp).fillMaxHeight().trackColor{_,y->hue=y*360f;hex="";error=false}){
                            drawRect(Brush.verticalGradient(rainbow))
                            val y=size.height*hue/360f
                            drawLine(Color.Black,Offset(0f,y),Offset(size.width,y),4.dp.toPx())
                            drawLine(Color.White,Offset(0f,y),Offset(size.width,y),2.dp.toPx())
                        }
                    }
                    val bg=Color(selected).compositeOver(cs.surface)
                    Box(Modifier.fillMaxWidth().height(38.dp).background(bg),contentAlignment=Alignment.Center){
                        Text("#%08X".format(selected),color=if(bg.luminance()>0.18f)Color.Black else Color.White,fontSize=17.sp)
                    }
                    val latest by rememberUpdatedState<(Float)->Unit>({opacity=it;hex="";error=false})
                    XimeSlider("不透明度","${(opacity*100).roundToInt()}%",opacity,0f..1f){latest(it)}
                    Row(verticalAlignment=Alignment.CenterVertically){
                        OutlinedTextField(hex,{hex=it.take(12);error=false},Modifier.weight(1f),placeholder={Text("RRGGBB / AARRGGBB",fontSize=13.sp)},singleLine=true,isError=error)
                        TextButton(onClick={parse()?.let{argb->
                            val a=FloatArray(3);android.graphics.Color.colorToHSV(argb,a)
                            hue=a[0];sat=a[1];value=a[2];opacity=(argb ushr 24)/255f;hex="";error=false
                        }}){Text("取色")}
                    }
                    if(error) Text("请输入 6 或 8 位十六进制色值",color=cs.error)
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End){
                    TextButton(onClick=dismiss){Text("取消")}
                    TextButton(onClick={if(hex.isBlank())confirm(selected) else parse()?.let(confirm)}){Text("确定")}
                }
            }
        }
    }
}
