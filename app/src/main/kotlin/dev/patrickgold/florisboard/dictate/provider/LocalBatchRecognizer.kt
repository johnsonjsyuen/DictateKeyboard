package dev.patrickgold.florisboard.dictate.provider

import android.os.Build
import androidx.annotation.Keep
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import dev.patrickgold.florisboard.dictate.audio.AudioDecode
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/** A borrowed, process-local batch decoder. Its owner serializes use and release. */
internal interface LocalBatchRecognizer {
    fun decode(samples: FloatArray): String
    fun release()
}

internal class SherpaBatchRecognizer(private val recognizer: OfflineRecognizer) : LocalBatchRecognizer {
    override fun decode(samples: FloatArray): String {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, AudioDecode.TARGET_SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun release() {
        recognizer.release()
        ModelHeap.afterUnload()
    }
}

/** Best-effort allocator trim after model release, never while a cached model is in use. */
@Keep
internal object ModelHeap {
    @JvmStatic private external fun purge()

    private val available = Build.VERSION.SDK_INT >= 28 &&
        runCatching { System.loadLibrary("dictate-heap") }.isSuccess

    fun afterUnload() {
        if (available) runCatching { purge() }
    }
}

/** Hold across acquire, all decode passes, and endUse so another caller cannot replace a live model. */
internal object LocalBatchExecution {
    private val mutex = Mutex()
    @Volatile
    internal var onBeforeLock: (() -> Unit)? = null
    @Volatile
    internal var onAfterLock: (suspend () -> Unit)? = null

    suspend fun <T> run(block: suspend () -> T): T {
        onBeforeLock?.invoke()
        return mutex.withLock { block() }
    }

    /**
     * Like [run], but bounds waiting to acquire the mutex by [timeoutMillis] so waiting behind a slow
     * preload counts against the caller's request budget. Preserves external cancellation while
     * translating lock-wait timeout expiry via [onTimeout].
     */
    suspend fun <T> runWithAcquireTimeout(
        timeoutMillis: Long,
        onTimeout: () -> Nothing,
        block: suspend () -> T,
    ): T {
        onBeforeLock?.invoke()
        if (timeoutMillis <= 0L) return mutex.withLock { block() }
        var locked = false
        try {
            try {
                withTimeout(timeoutMillis) {
                    mutex.lock()
                    locked = true
                    onAfterLock?.invoke()
                }
            } catch (_: TimeoutCancellationException) {
                // If the parent coroutine itself was cancelled (including by an outer timeout), rethrow that
                // cancellation rather than translating it into a local timeout exception.
                currentCoroutineContext().ensureActive()
                onTimeout()
            }
            return block()
        } finally {
            if (locked) mutex.unlock()
        }
    }
}
