package com.example.momento.core.media

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger

internal object MediaPressure {
    val preparing = AtomicInteger()
    @Volatile var resumeAfter = 0L
    fun lowMemory() = SystemClock.elapsedRealtime() < resumeAfter
    fun pauseBackground() = preparing.get() > 0 || lowMemory()
}
