package com.azime.input.core.workshop

import android.content.SharedPreferences
import org.json.JSONObject

internal object WorkshopOptions {
    val ranges=mapOf("key_height_dp" to 36..64,"bar_height_dp" to 1..72,"toolbar_height_dp" to 32..72,
        "font_size_key" to 12..30,"font_size_bar" to 12..28,"key_corner_dp" to 0..20,"row_gap_dp" to 1..10,"col_gap_dp" to 1..10,
        "keyboard_side_margin_dp" to 0..48,"long_press_ms" to 100..1000,"repeat_start_ms" to 50..500,"repeat_interval_ms" to 20..200,
        "swipe_threshold_dp" to 10..80,"space_label_offset" to -80..80,"bubble_x_dp" to 0..24,"bubble_y_extra_dp" to 5..40,
        "float_cand_count" to 1..9,"float_bg_alpha" to 20..100,"float_x_dp" to 0..400,"float_y_dp" to 20..400,"sound_vol" to 0..100)
    val flags=setOf("hint_long","hint_up","hint_down","hint_left","hint_right","bar_enabled","float_enable","float_first_accent","float_vertical_reverse","swipe_preview_above","sound_on","auto_page_by_input")
    val choices=mapOf("float_mode" to listOf("default","custom"),"float_orient" to listOf("h","v"),"embed_mode" to listOf("off","code","top"),"hand_mode" to listOf("off","left","right"),"o_ring_shape" to listOf("ring","square","eye"),"preferred_page" to listOf("symbols","numpad"))
    val allowed=ranges.keys+flags+choices.keys+"space_label"
    fun validate(k:String,v:String){
        require(when(k){
            in ranges -> v.toIntOrNull()?.let{it in ranges.getValue(k)}==true
            in flags -> v=="true" || v=="false"
            in choices -> v in choices.getValue(k)
            "space_label" -> v.length<=24 && v.none{it.isISOControl()}
            else -> false
        }){"不支持或参数超限：$k"}
    }
    fun write(edit:SharedPreferences.Editor, options:Map<String,String>){
        options.forEach{(k,v)-> validate(k,v);when(k){in ranges->edit.putInt(k,v.toInt());in flags->edit.putBoolean(k,v.toBoolean());else->edit.putString(k,v)}}
    }
    fun snapshot(p:SharedPreferences)=JSONObject(p.all.filterKeys{it in allowed}).toString()
    fun restore(e:SharedPreferences.Editor,raw:String){
        val j=JSONObject(raw);allowed.forEach{e.remove(it)};write(e,j.keys().asSequence().associateWith{j.get(it).toString()})
    }
}
