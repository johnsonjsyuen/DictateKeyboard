package dev.patrickgold.florisboard.dictate.provider

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SharedMemory
import android.os.SystemClock
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * A single sequential owner. Binder callbacks never wait for model work, and a driver hang only
 * blocks the calling worker until its deadline. A restarted process is never sent the failed job.
 */
internal class InferenceConnection(
    private val context: Context,
    private val modelId: String,
    private val remainingMs: () -> Long = { 45_000L },
) : CalibrationProbe, Closeable, ServiceConnection {
    private companion object {
        // Unbind is asynchronous. A new bind must not race the old service's onDestroy self-kill.
        val retiring = AtomicReference<IBinder?>()
    }

    private val connected = CompletableFuture<Messenger>()
    private val pending = AtomicReference<CompletableFuture<Bundle>?>()
    private val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
        pending.get()?.complete(message.data)
        true
    })
    @Volatile private var bound = false
    @Volatile private var closed = false
    private var gpu = false
    private var onUnloaded: (() -> Unit)? = null
    private var checkActive: () -> Unit = {}
    private var decodeDeadline = Long.MAX_VALUE

    /** Bound the entire runtime transaction, including driver identification and a cold model load. */
    fun <T> duringDecode(check: () -> Unit, block: () -> T): T {
        check(!closed) { "inference-disconnected" }
        checkActive = check
        decodeDeadline = SystemClock.elapsedRealtime() + 45_000
        try {
            return block()
        } finally {
            checkActive = {}
            decodeDeadline = Long.MAX_VALUE
        }
    }

    private fun <T> await(future: CompletableFuture<T>, capMs: Long): T {
        val deadline = minOf(decodeDeadline, SystemClock.elapsedRealtime() + capMs)
        while (true) {
            checkActive()
            val remaining = minOf(deadline - SystemClock.elapsedRealtime(), remainingMs())
            if (remaining <= 0) throw TimeoutException()
            try {
                return future.get(minOf(200, remaining), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Observe coroutine cancellation and the user's deadline while JNI is blocked.
            }
        }
    }

    @Synchronized
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        connected.complete(Messenger(binder))
    }
    override fun onServiceDisconnected(name: ComponentName) = close()
    override fun onNullBinding(name: ComponentName) = close()
    override fun onBindingDied(name: ComponentName) = close()

    /** Called only on the off-main requesting thread and outside the cancellation lock. */
    private fun awaitPreviousExit() {
        val previous = retiring.get() ?: return
        if (previous.isBinderAlive) {
            val exited = CompletableFuture<Unit>()
            val recipient = IBinder.DeathRecipient { exited.complete(Unit) }
            try {
                previous.linkToDeath(recipient, 0)
                await(exited, 2_000)
            } catch (_: RemoteException) {
                // Died between the liveness check and linkToDeath.
            } finally {
                runCatching { previous.unlinkToDeath(recipient, 0) }
            }
        }
        retiring.compareAndSet(previous, null)
    }

    @Synchronized
    private fun bind() {
        check(!closed)
        if (bound) return
        bound = context.bindService(Intent(context, InferenceService::class.java), this, Context.BIND_AUTO_CREATE)
        check(bound) { "inference-bind" }
    }

    /** Publish a successful runtime load atomically with registering for unexpected worker death. */
    @Synchronized
    fun trackResidency(report: (Boolean) -> Unit) {
        check(!closed)
        onUnloaded = { report(false) }
        report(true)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        onUnloaded?.invoke()
        onUnloaded = null
        val error = IllegalStateException("inference-disconnected")
        connected.getNow(null)?.binder?.let { retiring.set(it) }
        connected.completeExceptionally(error)
        pending.get()?.completeExceptionally(error)
        if (bound) runCatching { context.unbindService(this) }
    }

    private fun request(what: Int, args: Bundle = Bundle()): Bundle {
        check(Looper.myLooper() != Looper.getMainLooper())
        if (!bound) awaitPreviousExit()
        bind()
        val result = CompletableFuture<Bundle>()
        check(pending.compareAndSet(null, result))
        try {
            val endpoint = await(connected, 8_000)
            check(!closed)
            args.putString("id", modelId)
            endpoint.send(Message.obtain(null, what).apply {
                data = args
                replyTo = reply
            })
            val response = await(result, 45_000)
            response.getString("error")?.let { error(it) }
            return response
        } catch (e: Exception) {
            close()
            throw e
        } finally {
            pending.set(null)
        }
    }

    override fun openClDevice() = request(InferenceCommand.DEVICE).getString("device")

    override fun load(config: InferenceConfig): Long {
        val response = request(InferenceCommand.LOAD, Bundle().apply {
            putInt("threads", config.threads)
            putBoolean("gpu", config.gpu)
        })
        gpu = config.gpu
        check(!gpu || response.getBoolean("gpu")) { "gpu-load-fallback" }
        return response.getLong("ms")
    }

    override fun sample(clip: CalibrationClip): Sample {
        val response = request(InferenceCommand.SAMPLE, Bundle().apply { putInt("clip", clip.ordinal) })
        check(!gpu || response.getBoolean("gpu")) { "gpu-decode-fallback" }
        return Sample(requireNotNull(response.getString("text")), response.getLong("ms"))
    }

    /** Release calibrated weights before trying the OpenCL driver or publishing the final result. */
    fun unload() {
        request(InferenceCommand.RELEASE)
        gpu = false
    }

    /** Never put PCM in a Binder transaction or on disk. Only the two app processes hold this FD. */
    @RequiresApi(27)
    fun dictate(samples: FloatArray, language: String): Pair<String, Boolean> {
        require(samples.size in 1..CrispAsrGgufRecognizer.MAX_SAMPLES)
        SharedMemory.create("dictate", samples.size * 4).use { audio ->
            val bytes = audio.mapReadWrite()
            try {
                bytes.order(ByteOrder.nativeOrder()).asFloatBuffer().put(samples)
            } finally {
                SharedMemory.unmap(bytes)
            }
            val response = request(InferenceCommand.DICTATE, Bundle().apply {
                putParcelable("pcm", audio)
                putString("language", language)
            })
            return requireNotNull(response.getString("text")) to response.getBoolean("gpu")
        }
    }
}
