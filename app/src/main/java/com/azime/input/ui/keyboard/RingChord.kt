package com.azime.input.ui.keyboard

import androidx.compose.runtime.staticCompositionLocalOf

internal class RingChord {
    var shift:Long?=null
    var used=false
    fun press(id:Long){shift=id;used=false}
    fun release(id:Long){if(shift==id) shift=null}
    fun engage():Boolean {
        if(shift==null) return false
        used=true
        return true
    }
}
internal val LocalRingChord=staticCompositionLocalOf { RingChord() }
