package com.azime.input.ui.settings

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import com.azime.input.core.keyboard.KeyboardManager as KM
import com.azime.input.ui.keyboard.FloatArt
import com.azime.input.ui.keyboard.FloatLayout
import com.azime.input.ui.keyboard.keyboardColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FloatStudio(padding: PaddingValues) {
    var name by remember { mutableStateOf(KM.artName().ifBlank { KM.lastArt() }) }
    var enabled by remember { mutableStateOf(KM.artName().isNotBlank() && KM.floatEnabled()) }
    var left by remember(name) { mutableStateOf(KM.artLeft(name)) }
    var top by remember(name) { mutableStateOf(KM.artTop(name)) }
    var hold by remember { mutableStateOf(KM.artDelay()) }
    val names by produceState(initialValue = emptyList<String>()) {
        value = withContext(Dispatchers.IO) { FloatArt.names() }
    }
    val image = FloatArt.load(name)
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val colors = keyboardColors()
    val vertical = KM.floatOrientation() == "v"
    val custom = KM.floatMode() == "custom"
    val alpha = KM.floatBgAlpha()/100f
    MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xff23684e))) {
        Surface(Modifier.fillMaxSize().padding(padding), color = Color(0xfff6f7f5)) {
            Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
                SettingSwitchRow("启用图片悬浮窗", enabled) { on ->
                    enabled = on
                    KM.saveArtChoice(name)
                    if (on) KM.setFloatEnabled(true)
                    KM.setArt(if (on) name else "")
                }
                BoxWithConstraints(Modifier.fillMaxWidth().weight(0.42f).background(Color(0xffe6ebe8), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                    if (image == null) Text("正在读取图片。如未显示，请检查\nDocuments/Oime/images/悬浮窗/", modifier = Modifier.padding(12.dp))
                    else {
                        val w = minOf((config.screenWidthDp-8).coerceAtLeast(1).dp, with(density) { image.width.toDp() },
                            (config.screenHeightDp * 0.46f * image.width / image.height).dp)
                        val h = w * (image.height.toFloat()/image.width)
                        val scale = minOf(maxWidth.value/w.value,maxHeight.value/h.value,1f).coerceAtLeast(0.01f)
                        CompositionLocalProvider(LocalDensity provides Density(density.density*scale,density.fontScale)) {
                            FloatLayout(image,w,h,true,"z",listOf("可","可以","可是","可能","可用","可见","可好","可否","可惜").take(KM.floatCandCount()),
                                top,left,vertical,KM.floatFirstAccent(),KM.fontSizeBar().toFloat(),colors,custom,alpha,Color.White)
                        }
                    }
                }
                Text("${name.substringBeforeLast('.')}  ·  示例预览  ·  位置自动保存", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical=6.dp))
                Column(Modifier.weight(0.58f).verticalScroll(rememberScrollState())) {
                    key(name) {
                        XimeSlider("文字左右", "$left%",left.toFloat(),0f..80f) { left = it.toInt(); KM.setArtLeft(name,left) }
                        XimeSlider("文字上下", "$top%",top.toFloat(),0f..90f) { top = it.toInt(); KM.setArtTop(name,top) }
                    }
                    TextButton(onClick = {
                        top = FloatArt.top(name); left = 2
                        KM.setArtTop(name,top); KM.setArtLeft(name,left)
                    }) { Text("恢复此图默认位置") }
                    Text("背景图库 · 左右滑动选择",style = MaterialTheme.typography.titleMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp),modifier = Modifier.fillMaxWidth().padding(vertical=8.dp)) {
                        items(names,key={it}) { file ->
                            val thumb = FloatArt.load(file,240)
                            Column(Modifier.width(110.dp).border(if (file==name) 2.dp else 1.dp,
                                if (file==name) Color(0xff247453) else Color(0xffcbd4cf), RoundedCornerShape(10.dp))
                                .clickable {
                                    name = file; KM.saveArtChoice(file)
                                    if (enabled) KM.setArt(file)
                                }.padding(5.dp),horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.height(58.dp)) { if (thumb != null) Image(thumb,null,Modifier.fillMaxSize()) }
                                Text(file.substringBeforeLast('.'),maxLines = 1,fontSize = 14.sp)
                            }
                        }
                    }
                    XimeSlider("图片延迟关闭", if (hold==0) "立即" else "$hold ms", hold.toFloat(),0f..2000f) {
                        hold = ((it+25f)/50).toInt()*50; KM.setArtDelay(hold)
                    }
                    Text("上屏后只保留背景图。关闭图片模式时沿用普通悬浮窗。",style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }
}
