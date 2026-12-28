package com.example.momento.feature.moment.data.local

import android.graphics.Bitmap
import android.os.SystemClock
import com.example.momento.core.media.MediaMemoryPolicy
import com.example.momento.core.media.MediaPressure
import com.example.momento.core.realtime.RealtimeNetworkMonitor
import com.example.momento.core.user.data.CurrentUserStore
import com.example.momento.feature.moment.domain.model.Moment
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal data class MomentMediaKey(
    val session: CurrentUserStore.Session,
    val photoId: String,
    val ownerId: String,
    val url: String,
) {
    val accountId = checkNotNull(session.userId)
    fun matches(row: CachedMomentEntity) = row.accountId == accountId && row.photoId == photoId &&
        row.ownerId == ownerId && row.imageUrl == url

    // Session objects are freshly allocated for each call. Use their generation for equality.
    override fun equals(other: Any?) = other is MomentMediaKey && session.generation == other.session.generation &&
        accountId == other.accountId && photoId == other.photoId && ownerId == other.ownerId && url == other.url
    override fun hashCode() = 31 * photoId.hashCode() + session.generation.hashCode()
}

internal class BitmapResourceLimiter(val policy: MediaMemoryPolicy) {
    var reserved = 0L
        private set
    var peak = 0L
        private set

    fun cost(bitmap: Bitmap?, edge: Int): Long {
        if (bitmap == null) return 4L * edge * edge + MediaMemoryPolicy.MIB
        val ratio = edge.toDouble() / maxOf(bitmap.width, bitmap.height)
        val extra = if (ratio < 1) {
            4L * (bitmap.width * ratio).roundToInt().coerceAtLeast(1) *
                (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        } else 0L
        return bitmap.allocationByteCount.toLong() + extra + MediaMemoryPolicy.MIB
    }

    // All calls run under the coordinator lock. Waiting bitmaps are charged as well.
    fun reserve(bytes: Long): Boolean {
        if (bytes > policy.bitmapBudget - reserved) return false
        reserved += bytes
        peak = maxOf(peak, reserved)
        return true
    }
    fun release(bytes: Long) {
        reserved -= bytes
        check(reserved >= 0)
    }
}

internal enum class PreviewAdmission { ACCEPTED, JOINED, DEFERRED, INVALIDATED }
internal data class PreviewTicket(val state: PreviewAdmission, val result: Deferred<File?>)
internal data class PreviewStats(val active: Int, val waiting: Int, val waitingBitmaps: Int,
    val reserved: Long, val peak: Long, val deferred: Int, val joined: Int)

/** Never suspend a producer while it owns a bitmap. Only jobs admitted below can retain pixels. */
internal class PreviewSaveCoordinator(
    private val scope: CoroutineScope,
    private val users: CurrentUserStore,
    private val network: RealtimeNetworkMonitor,
    policy: MediaMemoryPolicy,
    private val process: suspend (MomentMediaKey, PreviewQuality, Bitmap?) -> File?,
) {
    private class Request(val key: MomentMediaKey, var quality: PreviewQuality) {
        val result = CompletableDeferred<File?>()
        var bitmap: Bitmap? = null
        var bytes = 0L
        var job: Job? = null
        var retries = 0
        var after = 0L
        var reload = false
    }

    private val limiter = BitmapResourceLimiter(policy)
    private val queued = mutableListOf<Request>()
    private val active = mutableSetOf<Request>()
    private var wakeup: Job? = null
    private var deferred = 0
    private var joined = 0

    init {
        scope.launch {
            users.sessionVersion.collect {
                cancelWhere { it.session.generation != users.sessionVersion.value }
            }
        }
    }

    @Synchronized fun stats() = PreviewStats(active.size, queued.size, queued.count { it.bitmap != null },
        limiter.reserved, limiter.peak, deferred, joined)

    @Synchronized fun offer(session: CurrentUserStore.Session, photo: Moment, quality: PreviewQuality,
                            bitmap: Bitmap?): PreviewTicket {
        if (users.sessionVersion.value != session.generation || bitmap?.isRecycled == true) {
            return PreviewTicket(PreviewAdmission.INVALIDATED, CompletableDeferred<File?>(null))
        }
        val key = MomentMediaKey(session, photo.id, photo.ownerId, photo.imageUrl)
        val running = active.firstOrNull { it.key == key && it.quality.edge >= quality.edge }
        val waiting = queued.firstOrNull { it.key == key }
        val earlier = running ?: waiting
        if (earlier != null) {
            if (waiting === earlier && quality > earlier.quality) {
                if (quality.edge > earlier.quality.edge) dropPixels(earlier)
                earlier.quality = quality
                earlier.after = 0
            }
            if (waiting === earlier && earlier.bitmap == null && quality >= earlier.quality) {
                admitPixels(earlier, bitmap)
            }
            joined++
            dispatch()
            return PreviewTicket(PreviewAdmission.JOINED, earlier.result)
        }

        val next = Request(key, quality)
        if (queued.size >= 200) {
            val victim = queued.minBy { it.quality }
            if (victim.quality > quality) {
                return PreviewTicket(PreviewAdmission.INVALIDATED, CompletableDeferred<File?>(null))
            }
            discard(victim)
        }
        admitPixels(next, bitmap)
        val delayed = bitmap != null && next.bitmap == null
        if (delayed) {
            deferred++
            // Give the UI a chance to finish the burst before competing for a network slot.
            if (quality != PreviewQuality.DETAIL) next.after = SystemClock.elapsedRealtime() + 250
        }
        queued.add(next)
        dispatch()
        return PreviewTicket(if (delayed) PreviewAdmission.DEFERRED else PreviewAdmission.ACCEPTED, next.result)
    }

    private fun admitPixels(item: Request, bitmap: Bitmap?) {
        if (bitmap == null || bitmap.config == Bitmap.Config.HARDWARE || MediaPressure.lowMemory()) return
        val held = queued.firstOrNull { it.bitmap != null }
        if (held != null) {
            if (held.quality >= item.quality) return
            dropPixels(held)
        }
        val cost = limiter.cost(bitmap, item.quality.edge)
        if (limiter.reserve(cost)) {
            item.bitmap = bitmap
            item.bytes = cost
            item.after = 0
        }
    }

    private fun dropPixels(item: Request) {
        limiter.release(item.bytes)
        item.bytes = 0L
        item.bitmap = null
    }

    private fun discard(item: Request) {
        queued.remove(item)
        dropPixels(item)
        item.result.complete(null)
    }

    @Synchronized fun cancelWhere(matches: (MomentMediaKey) -> Boolean) {
        queued.filter { matches(it.key) }.forEach(::discard)
        active.filter { matches(it.key) }.forEach { it.job?.cancel() }
    }

    private fun dispatch() {
        while (active.size < limiter.policy.workers && queued.isNotEmpty()) {
            val now = SystemClock.elapsedRealtime()
            val next = queued.filter { candidate ->
                candidate.after <= now && active.none { it.key == candidate.key } &&
                    (candidate.quality == PreviewQuality.DETAIL || candidate.bitmap != null ||
                        (!MediaPressure.pauseBackground() && active.none { it.reload }))
            }.maxWithOrNull(compareBy<Request> { it.quality }.thenBy { it.bitmap != null })
            if (next == null) {
                val wait = queued.map { it.after - now }.filter { it > 0 }.minOrNull()?.coerceAtMost(1000) ?: 1000L
                if (wakeup?.isActive != true) wakeup = scope.launch {
                    delay(wait)
                    synchronized(this@PreviewSaveCoordinator) {
                        wakeup = null
                        dispatch()
                    }
                }
                return
            }
            if (next.bytes == 0L) {
                val bytes = limiter.cost(null, next.quality.edge)
                if (!limiter.reserve(bytes)) {
                    val held = queued.firstOrNull { it.bitmap != null } ?: return
                    dropPixels(held)
                    continue
                }
                next.bytes = bytes
            }
            queued.remove(next)
            active.add(next)
            next.reload = next.bitmap == null && next.quality != PreviewQuality.DETAIL
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { execute(next) }
            next.job = job
            job.invokeOnCompletion { failure ->
                synchronized(this) {
                    active.remove(next)
                    dropPixels(next)
                    next.job = null
                    if (failure != null) next.result.complete(null)
                    if (!next.result.isCompleted && queued.size < 200 &&
                        next.key.session.generation == users.sessionVersion.value) queued.add(next)
                    else next.result.complete(null)
                    dispatch()
                }
            }
            job.start()
        }
    }

    private suspend fun execute(item: Request) {
        try {
            if (item.reload && (users.isUsingCachedSession() || !network.hasNetwork())) {
                item.after = SystemClock.elapsedRealtime() + 2000
                return
            }
            item.result.complete(process(item.key, item.quality, item.bitmap))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val status = failure as? PreviewFetchFailure
            val temporary = status?.status in listOf(408, 429, 500, 502, 503, 504) ||
                (status == null && failure is IOException)
            if (item.reload && temporary && item.retries < 2) {
                val wait = if (item.retries++ == 0) 2L else 10L
                item.after = SystemClock.elapsedRealtime() + maxOf(wait, status?.retrySeconds ?: 0L) * 1000
            } else item.result.completeExceptionally(failure)
        }
    }
}
