package com.azime.input.ui.keyboard

import com.azime.input.data.model.Key
import com.azime.input.core.workshop.Patch
import kotlinx.coroutines.*

/** Only keys explicitly bound to multi-tap wait for another tap. */
internal class WorkshopTap(private val scope:CoroutineScope,private val emit:(KeyAction)->Unit){
    private var pending:Job?=null
    private var id=""
    private var count=0
    private var action:(()->Unit)?=null
    private val session=FloatArt.session
    fun cancel(){pending?.cancel();pending=null;action=null;count=0;id=""}
    private fun flush(){val f=action;cancel();if(session==FloatArt.session) f?.invoke()}
    fun finish(){flush()}
    fun tap(key:Key,composition:Boolean,selected:Int,candidates:Int,normal:()->Unit){
        val code=Patch.id(key)
        if(id!=code) flush()
        val single=if(composition)key.composingAction?:key.tapAction else key.tapAction
        fun fire(s:String?){
            when {
                s==null -> if(selected>=0)emit(KeyAction.Candidate(selected)) else normal()
                s=="none" -> Unit
                s.startsWith("select_") && s!="select_all" -> s.substringAfter('_').toIntOrNull()?.let{if(it in 1..candidates)emit(KeyAction.Candidate(it-1))}
                s.length==1 && s[0] in 'a'..'z' -> emit(KeyAction.CharKey(s[0]))
                else -> emit(KeyAction.Resolved(s))
            }
        }
        if(key.doubleAction==null && key.tripleAction==null){fire(single);return}
        id=code;pending?.cancel();count++
        val n=count
        action=when(n){
            1 -> {{fire(single)}}
            2 -> {{if(key.doubleAction!=null)fire(key.doubleAction) else {fire(single);fire(single)}}}
            else -> {{fire(key.tripleAction)}}
        }
        if(n>=3 || (n==2 && key.tripleAction==null)){flush();return}
        pending=scope.launch{delay(260);flush()}
    }
}
