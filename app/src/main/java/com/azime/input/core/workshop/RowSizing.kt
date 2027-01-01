package com.azime.input.core.workshop

import com.azime.input.data.model.KeyboardRow

internal object RowSizing {
    fun factor(row:KeyboardRow):Float = row.keys.maxOfOrNull {
        if(it.code=="spacer") 0f else it.height.coerceIn(0.5f,2f)
    }?.takeIf{it>0f} ?: 1f

    fun scale(rows:List<KeyboardRow>,ratio:Double):List<KeyboardRow>{
        require(ratio.isFinite() && ratio>0){"无效缩放比例"}
        return rows.mapIndexed{i,row->
            val target=factor(row)*ratio
            require(target in 0.499999..2.000001){"第 ${i+1} 排超出高度范围（0.5～2 倍），已取消整次缩放"}
            row.copy(keys=row.keys.map{it.copy(height=(it.height*ratio).toFloat().coerceIn(0.5f,2f))})
        }
    }
}
