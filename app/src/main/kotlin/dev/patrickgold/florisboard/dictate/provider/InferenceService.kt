package dev.patrickgold.florisboard.dictate.provider

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import androidx.annotation.RequiresApi
import dev.patrickgold.florisboard.R
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object CalibrationAudio {
    fun read(context: Context, clip: CalibrationClip): FloatArray {
        val id = when (clip) {
            CalibrationClip.SHORT -> R.raw.calibration_short
            CalibrationClip.TYPICAL -> R.raw.calibration_typical
        }
        val bytes = context.resources.openRawResource(id).use { it.readBytes() }
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(pcm.remaining()) { pcm.get() / 32768f }
    }
}

internal object InferenceCommand {
    const val LOAD = 1
    const val SAMPLE = 2
    const val DEVICE = 3
    const val DICTATE = 4
    const val RELEASE = 5
}

/**
 * The only production process that loads OpenCL. A trial can address two APK resources and
 * installed catalog models, never an arbitrary path. All JNI and model ownership is serialized
 * off the service main thread so that unbinding can terminate even a wedged driver.
 */
class InferenceService : Service() {
    private val worker = HandlerThread("offline-inference")
    private lateinit var receiver: Messenger
    private var recognizer: LocalBatchRecognizer? = null
    private var loaded: InferenceConfig? = null
    private var modelId: String? = null

    override fun onCreate() {
        super.onCreate()
        worker.start()
        receiver = Messenger(Handler(worker.looper) { message ->
            if (message.sendingUid == Process.myUid()) {
                val response = try {
                    execute(message)
                } catch (t: Throwable) {
                    val failure = when (t) {
                        is OutOfMemoryError -> "out-of-memory"
                        is LinkageError -> "missing-library"
                        else -> "inference-failed"
                    }
                    Bundle().apply { putString("error", failure) }
                }
                runCatching { message.replyTo.send(Message.obtain().apply { data = response }) }
            }
            true
        })
    }

    override fun onBind(intent: Intent): IBinder = receiver.binder

    override fun onDestroy() {
        super.onDestroy()
        // A native driver may ignore Java cancellation or retain its entire program cache.
        // This non-exported service has a dedicated process and one binding at a time.
        Process.killProcess(Process.myPid())
    }

    private fun execute(message: Message): Bundle {
        val reply = Bundle()
        val args = message.data
        val id = requireNotNull(args.getString("id"))
        when (message.what) {
            InferenceCommand.DEVICE -> {
                require(id == LocalModelCatalog.COHERE_TRANSCRIBE_2.id)
                reply.putString("device", CrispAsrNative.openClDevice())
            }
            InferenceCommand.RELEASE -> release()
            InferenceCommand.LOAD -> {
                val spec = requireNotNull(LocalModelCatalog.byId(id))
                require(OptimizationProfile.supports(spec) && spec.supportsAnyAbi(LocalModelRuntime.abis))
                val config = InferenceConfig(args.getInt("threads"), args.getBoolean("gpu"))
                val existing = recognizer as? CrispAsrGgufRecognizer
                val reuse = id == modelId && loaded?.gpu == false && !config.gpu &&
                    (loaded == config || existing?.setCpuThreads(config.threads) == true)
                if (!reuse) {
                    release()
                    val dir = LocalTranscriptionProvider.modelDir(this, id)
                    if (config.gpu) require(OptimizationProfile.canProbeGpu(spec, dir))
                    val start = SystemClock.elapsedRealtime()
                    recognizer = BatchRecognizerFactory.create(
                        dir, config, "", File(noBackupFilesDir, "cohere-opencl-cache"),
                    )
                    reply.putLong("ms", SystemClock.elapsedRealtime() - start)
                }
                modelId = id
                loaded = config
            }
            InferenceCommand.SAMPLE, InferenceCommand.DICTATE -> {
                check(id == modelId)
                val rec = checkNotNull(recognizer)
                val audio = if (message.what == InferenceCommand.SAMPLE) {
                    CalibrationAudio.read(this, CalibrationClip.entries[args.getInt("clip")])
                } else {
                    check(loaded?.gpu == true)
                    if (Build.VERSION.SDK_INT < 27) error("Shared memory unavailable")
                    (rec as CrispAsrGgufRecognizer).language = args.getString("language").orEmpty()
                    readSharedAudio(args)
                }
                val start = SystemClock.elapsedRealtime()
                val text = rec.decode(audio)
                reply.putLong("ms", (SystemClock.elapsedRealtime() - start).coerceAtLeast(1))
                reply.putString("text", text)
            }
            else -> error("Unknown inference operation")
        }
        // The native layer can silently recover onto CPU on either load or decode.
        if (loaded?.gpu == true) {
            val info = (recognizer as CrispAsrGgufRecognizer).backendInfo()
            reply.putBoolean("gpu", info.startsWith("enc=OpenCL("))
        }
        return reply
    }

    @RequiresApi(27)
    @Suppress("DEPRECATION")
    private fun readSharedAudio(args: Bundle): FloatArray {
        return requireNotNull(args.getParcelable<SharedMemory>("pcm")).use { memory ->
            require(memory.size in 4..(4 * CrispAsrGgufRecognizer.MAX_SAMPLES) && memory.size % 4 == 0)
            val bytes = memory.mapReadOnly()
            try {
                val pcm = bytes.order(ByteOrder.nativeOrder()).asFloatBuffer()
                FloatArray(pcm.remaining()).also { pcm.get(it) }
            } finally {
                SharedMemory.unmap(bytes)
            }
        }
    }

    private fun release() {
        recognizer?.release()
        recognizer = null
        modelId = null
        loaded = null
    }
}
