package com.example.momento.core.media

import android.app.ActivityManager
import android.content.Context
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.request.allowHardware
import com.example.momento.core.user.data.CurrentUserStore
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

data class MediaMemoryPolicy(val cacheBytes: Long, val bitmapBudget: Long, val workers: Int) {
    companion object {
        const val MIB = 1024L * 1024
        fun device(context: Context): MediaMemoryPolicy {
            val jvm = Runtime.getRuntime()
            return calculate(jvm.maxMemory(), jvm.availableProcessors(),
                context.getSystemService(ActivityManager::class.java).isLowRamDevice)
        }

        fun calculate(heap: Long, cores: Int, low: Boolean): MediaMemoryPolicy {
            val cache = if (low) minOf(heap / 10, 24 * MIB) else minOf(heap * 15 / 100, 48 * MIB)
            val budget = (heap / MIB / 12).coerceIn(10L, if (low) 12L else 32L) * MIB
            return MediaMemoryPolicy(cache, budget, if (low || cores < 4 || budget < 20 * MIB) 1 else 2)
        }
    }
}

/** Share the engine work, never the caller's target, callbacks or permission check. */
@Singleton
class MomentImageCoordinator @Inject constructor(
    private val users: CurrentUserStore,
    private val scope: CoroutineScope,
) : Interceptor {
    private data class Key(val epoch: Long, val source: String, val options: List<Any?>)
    private class Flight(val work: Deferred<ImageResult>, var readers: Int = 0)
    private val flights = mutableMapOf<Key, Flight>()
    @Volatile var memory: MemoryCache? = null
    internal var onDenied: ((CurrentUserStore.Session, String) -> Unit)? = null
    val leaders = AtomicInteger()
    val followers = AtomicInteger()

    init {
        scope.launch {
            users.sessionVersion.collect {
                synchronized(flights) {
                    val current = users.sessionVersion.value
                    flights.filterKeys { it.epoch != current }.values.toList().forEach { it.work.cancel() }
                    memory?.let { cache ->
                        cache.keys.filter { key -> key.extras[EPOCH]?.let { it != current.toString() } == true }
                            .forEach { key -> cache.remove(key) }
                    }
                }
            }
        }
    }

    fun invalidate(source: String) {
        synchronized(flights) {
            flights.filterKeys { it.source == source }.values.toList().forEach { it.work.cancel() }
            memory?.let { cache ->
                cache.keys.filter { it.key == source || it.extras[SOURCE] == source }.forEach { cache.remove(it) }
            }
        }
    }

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val source = request.data.toString()
        if (request.memoryCacheKeyExtras[MEDIA] == null) return chain.proceed()
        val epoch = users.sessionVersion.value
        val tagged = request.newBuilder()
            .diskCachePolicy(CachePolicy.DISABLED)
            .memoryCacheKeyExtra(EPOCH, epoch.toString())
            .memoryCacheKeyExtra(SOURCE, source)
            .build()
        val key = Key(epoch, source, listOf(chain.size, request.scale, request.precision,
            request.allowHardware, request.memoryCacheKeyExtras, request.memoryCachePolicy))
        val flight = synchronized(flights) {
            val active = flights[key]
            if (active != null && !active.work.isCompleted && !active.work.isCancelled) {
                followers.incrementAndGet()
                active
            } else {
                leaders.incrementAndGet()
                Flight(scope.async(start = CoroutineStart.LAZY) {
                    if (epoch != users.sessionVersion.value) throw CancellationException("Expired session")
                    chain.withRequest(tagged).proceed().also { result ->
                        val status = ((result as? ErrorResult)?.throwable as? coil3.network.HttpException)
                            ?.response?.code
                        if (status == 403 || status == 404) {
                            users.sessionOrNull()?.takeIf { it.generation == epoch }?.let { onDenied?.invoke(it, source) }
                        }
                    }
                }).also { flights[key] = it }
            }.also { it.readers++ }
        }
        try {
            val result = flight.work.await()
            if (epoch != users.sessionVersion.value) throw CancellationException("Expired session")
            return when (result) {
                is SuccessResult -> result.copy(request = request)
                is ErrorResult -> result.copy(request = request)
            }
        } finally {
            synchronized(flights) {
                if (--flight.readers == 0) {
                    if (flights[key] === flight) flights.remove(key)
                    flight.work.cancel()
                }
            }
        }
    }

    companion object {
        const val MEDIA = "moment.quality"
        private const val EPOCH = "moment.session"
        private const val SOURCE = "moment.source"
    }
}
