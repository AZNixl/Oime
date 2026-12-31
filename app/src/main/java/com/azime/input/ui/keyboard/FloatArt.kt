package com.azime.input.ui.keyboard

import android.graphics.BitmapFactory
import com.azime.input.core.storage.StorageManager
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import java.io.File
import kotlinx.coroutines.*

internal object FloatArt {
    var session by mutableStateOf(0L)
    var visible by mutableStateOf(false)
    fun reset() { visible = false; session++ }
    private fun folder() = StorageManager.floatImagesDir
    fun names() = folder().listFiles()?.filter { it.isFile && it.extension.equals("png", true) }?.map { it.name }?.sorted().orEmpty()
    fun decode(name: String, limit: Int = 1600): ImageBitmap? = runCatching {
        if (name.isBlank() || name != File(name).name || !name.endsWith(".png", true)) return null
        val path = File(folder(), name).path
        val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opt)
        if (opt.outWidth !in 1..4096 || opt.outHeight !in 1..4096) return null
        while (maxOf(opt.outWidth, opt.outHeight) / opt.inSampleSize.coerceAtLeast(1) > limit) opt.inSampleSize = opt.inSampleSize.coerceAtLeast(1) * 2
        opt.inJustDecodeBounds = false
        BitmapFactory.decodeFile(path, opt)?.asImageBitmap()
    }.getOrNull()
    @Composable fun load(name: String, limit: Int = 1600): ImageBitmap? {
        val image = remember(name) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(name) { if (name.isNotBlank()) image.value = withContext(Dispatchers.IO) { decode(name, limit) } }
        return image.value
    }
    fun top(name: String) = when (name.substringBeforeLast('.')) {
        "明日香" -> 60
        "初音未来" -> 45
        "蜡笔小新" -> 37
        "伊蕾娜" -> 55
        "AA-12" -> 62
        "FX-05-A" -> 58
        "TKB-308" -> 58
        else -> 60
    }
}
