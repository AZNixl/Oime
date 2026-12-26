package com.azime.input.core.diag

import android.os.Debug
import android.os.SystemClock
import kotlinx.coroutines.*

internal class Samples(capacity: Int = 512) {
    private val values = LongArray(capacity)
    private var count = 0L
    @Synchronized fun add(us: Long) {
        values[(count % values.size).toInt()] = us
        count++
    }
    fun summary(): String {
        val (total, a) = synchronized(this) { count to values.copyOf(minOf(count, values.size.toLong()).toInt()) }
        if (a.isEmpty()) return "0/-"
        a.sort()
        fun p(q: Int) = a[(a.size * q - 1) / 100]
        return "$total/${p(50)}/${p(95)}/${p(99)}"
    }
}

/** Process totals and rolling percentiles. Never accept key codes or text. */
internal object Perf {
    val queue = Samples()
    val rime = Samples()
    val nextDraw = Samples()
    val open = Samples()
    private var job: Job? = null
    private val start = SystemClock.elapsedRealtime()
    @Volatile private var last = -60000L
    fun show(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                if (now - last >= 60000L) {
                    last = now
                    runCatching {
                        val rt = Runtime.getRuntime()
                        val javaKb = (rt.totalMemory() - rt.freeMemory()) / 1024
                        val line = "t=${(now-start)/1000}s pssKB=${Debug.getPss()} javaKB=$javaKb nativeKB=${Debug.getNativeHeapAllocatedSize()/1024} gc=${Debug.getRuntimeStat("art.gc.gc-count")} gcMs=${Debug.getRuntimeStat("art.gc.gc-time")} n/p50/p95/p99_us queue=${queue.summary()} rime=${rime.summary()} nextDraw=${nextDraw.summary()} open=${open.summary()}"
                        Diag.dir()?.let { dir ->
                            val file = java.io.File(dir, "perf-baseline.txt")
                            if (file.length() > 512 * 1024) file.delete()
                            file.appendText("$line\n")
                        }
                    }
                }
                delay((60000L - (now - last)).coerceAtLeast(1000L))
            }
        }
    }
    fun hide() { job?.cancel(); job = null }
}
