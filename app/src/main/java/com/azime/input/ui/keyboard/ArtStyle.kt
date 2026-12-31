package com.azime.input.ui.keyboard

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import com.azime.input.core.keyboard.KeyboardManager as KM
import kotlinx.coroutines.*
import org.json.JSONObject

internal class ArtStyle(val file:String,val land:Boolean,val values:Map<String,Int>) {
    fun k(id:String) = when(id){
        "left","top","dy" -> "$file/$land/$id"
        "code","word","note","firstNote","count","wait","a","b","scale","alpha","fg","first","bg","ink","paper","arrow","arrowBg","hint","firstHint" -> "$file/$id"
        else -> id
    }
    operator fun get(id:String):Int = values[k(id)] ?: when(id){
        "left" -> KM.artLeft(file)
        "top" -> KM.artTop(file)
        "wait" -> KM.artDelay()
        "count" -> KM.floatCandCount()
        "word" -> KM.fontSizeBar().toInt()
        "code" -> (KM.fontSizeBar()*0.7f).toInt()
        "firstNote","note" -> 12
        "scale","numSize" -> 100
        "alpha" -> if(KM.floatMode()=="custom") KM.floatBgAlpha() else 100
        "numR" -> 6
        "numbers","comments","sep" -> 1
        "accent" -> if(KM.floatFirstAccent()) 1 else 0
        "a" -> 10
        "b" -> 30
        "position" -> 3
        "fg","ink" -> 0xff202124.toInt()
        "hint","firstHint","arrow","numColor" -> 0xff52665f.toInt()
        "first" -> 0xffffffff.toInt()
        "bg" -> 0xff368c59.toInt()
        else -> 0
    }
    fun on(id:String)=get(id)!=0
    fun count(n:Int)=if(get("count")<0)n else get("count").coerceIn(0,n)
    companion object {
        fun read():Map<String,Int> = runCatching { val j=JSONObject(KM.studioData()); j.keys().asSequence().associateWith { j.getInt(it) } }.getOrDefault(emptyMap())
        var rotating by mutableStateOf("")
        var ready by mutableStateOf(false)
        var due = 0L
        var rev = -1
        @Composable fun live(land:Boolean):ArtStyle? {
            val base = KM.artName()
            if(base.isBlank() || !KM.floatEnabled()) return null
            val version=KM.studioRev()
            val data=remember(version){read()}
            val file=if(rev==version && rotating.isNotBlank() && data["random"]==1) rotating else base
            return remember(file,land,version){ArtStyle(file,land,data)}
        }
        @Composable fun rotate(s:ArtStyle?,busy:Boolean) {
            val version=KM.studioRev()
            LaunchedEffect(version,s?.file,busy,FloatArt.visible) {
                if(version!=rev){ rotating=""; due=0; rev=version }
                if(s==null || !s.on("random") || !FloatArt.visible) return@LaunchedEffect
                val lo=minOf(s["a"],s["b"]);val hi=maxOf(s["a"],s["b"])
                fun now()=android.os.SystemClock.elapsedRealtime()
                if(due==0L) due=now()+(lo..hi).random()*60000L
                if(busy) return@LaunchedEffect
                delay((due-now()).coerceAtLeast(0L))
                val other=withContext(Dispatchers.IO){FloatArt.names().filter{it!=s.file}.randomOrNull()}
                due=0L
                if(other!=null) rotating=other
            }
        }
    }
}

@Composable internal fun ArtWord(s:ArtStyle,i:Int,word:String,note:String) {
    val first=i==0 && s.on("accent")
    val ink=Color(s[if(first) "first" else "fg"])
    val size=s["word"]
    fun px(id:String)=s[id]
    val d=LocalDensity.current
    Row(Modifier.background(if(first) Color(s["bg"]) else Color.Transparent,RoundedCornerShape(5.dp)).padding(horizontal=2.dp),verticalAlignment=Alignment.CenterVertically){
        if(s.on("numbers")) Text((i+1).toString()+if(s.on("dot")) "." else "",color=if(s.on("tint")) Color(s["numColor"]) else ink,
            fontSize=(size.coerceAtLeast(10)*0.62f*s["numSize"]/100f).sp,maxLines=1,
            modifier=Modifier.padding(start=with(d){px("numL").toDp()},end=with(d){px("numR").toDp()}).offset(y=with(d){px("rise").toDp()}))
        if(size>0) Text(word,fontSize=size.sp,color=ink,maxLines=1,modifier=Modifier.padding(start=with(d){px("wordL").toDp()},end=with(d){px("wordR").toDp()}))
        val n=s[if(i==0) "firstNote" else "note"]
        if(n>0 && s.on("comments") && note.isNotBlank()) Text(note,fontSize=n.sp,maxLines=1,color=Color(s[if(i==0) "firstHint" else "hint"]))
    }
}

@Composable internal fun ArtLine(s:ArtStyle,code:String,words:List<String>,notes:List<String>,w:Dp,h:Dp,preview:Boolean,choose:((Int)->Unit)?) {
    val dy=if(preview) 0.dp else with(LocalDensity.current){s["dy"].toDp()}
    val band=h*0.19f
    val y=h*(s["top"]/100f)+dy
    val x=w*(s["left"]/100f)
    val scroll=rememberScrollState()
    LaunchedEffect(code,s.file){scroll.scrollTo(0)}
    Box(Modifier.size(w,h)) {
        Row(Modifier.offset(x=x,y=y).width((w-x).coerceAtLeast(1.dp)).height(band).horizontalScroll(scroll,enabled=!preview),verticalAlignment=Alignment.CenterVertically){
            if(s["code"]>0) Text(code,color=Color(s["ink"]),fontSize=s["code"].sp,maxLines=1,modifier=Modifier.background(Color(s["paper"])))
            if(s.on("sep") && words.isNotEmpty()) Text(" ^ ",color=Color(s["arrow"]),fontSize=s["code"].coerceAtLeast(12).sp,modifier=Modifier.background(Color(s["arrowBg"])))
            words.forEachIndexed { i,text ->
                Box(if(choose!=null) Modifier.clickable { choose(i) } else Modifier) { ArtWord(s,i,text,notes.getOrNull(i).orEmpty()) }
                Spacer(Modifier.width(5.dp))
            }
        }
    }
}
