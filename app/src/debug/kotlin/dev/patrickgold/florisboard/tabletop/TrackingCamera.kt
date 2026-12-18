/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.patrickgold.florisboard.tabletop

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.View
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Composing this opens the rear camera. The caller grants permission first and removes this when
 * the IME panel is hidden. Callbacks run on main. Each bitmap is immutable, display-upright and
 * unmirrored, and its landmarks refer to those exact pixels. Frame times use the camera clock.
 */
// IME composition can remain paused while hidden. Release synchronously in service callbacks.
private var activeCamera: TrackingCameraSession? = null

internal fun stopTabletopCamera() {
    activeCamera?.close()
    activeCamera = null
}

@Composable
fun TrackingCamera(
    wideAngle: Boolean = true,
    onZoomChanged: (minZoom: Float, activeZoom: Float) -> Unit = { _, _ -> },
    onFrame: (Bitmap, HandsFrame) -> Unit,
    onError: (String) -> Unit,
) {
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val currentOnFrame = rememberUpdatedState(onFrame)
    val currentOnError = rememberUpdatedState(onError)
    val currentOnZoomChanged = rememberUpdatedState(onZoomChanged)
    val sessionHolder = remember(view) { arrayOfNulls<TrackingCameraSession>(1) }
    DisposableEffect(view) {
        val session = TrackingCameraSession(
            view = view,
            initialWideAngle = wideAngle,
            onZoomChanged = { minZoom, activeZoom -> currentOnZoomChanged.value(minZoom, activeZoom) },
            onFrame = { bitmap, frame -> currentOnFrame.value(bitmap, frame) },
            onError = { currentOnError.value(it) },
        )
        sessionHolder[0] = session
        stopTabletopCamera()
        activeCamera = session
        session.start()
        onDispose {
            sessionHolder[0] = null
            if (activeCamera === session) stopTabletopCamera() else session.close()
        }
    }
    LaunchedEffect(view, wideAngle) {
        sessionHolder[0]?.setWideAngle(wideAngle)
    }
    LaunchedEffect(view, configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp) {
        view.display?.rotation?.let { sessionHolder[0]?.updateRotation(it) }
    }
}

private class TrackingCameraSession(
    private val view: View,
    initialWideAngle: Boolean,
    private val onZoomChanged: (Float, Float) -> Unit,
    private val onFrame: (Bitmap, HandsFrame) -> Unit,
    private val onError: (String) -> Unit,
) : LifecycleOwner {
    private val context: Context = view.context.applicationContext
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "tabletop-tracking") }
    private val closed = AtomicBoolean()
    private val deliveryPending = AtomicBoolean()

    // Detector and clock are confined to the worker, including native initialization and close.
    private var landmarker: HandLandmarker? = null
    private val clock = TrackingVideoClock()

    // Binding, display updates, callbacks, and shutdown are main-thread only.
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var camera: Camera? = null
    private var displayManager: DisplayManager? = null
    private var wantWideAngle: Boolean = initialWideAngle
    private var lastAppliedZoom: Float? = null
    private var usingAuxWideCamera: Boolean = false
    private var receivedFirstFrame: Boolean = false
    private val frameTimeout = Runnable {
        if (usingAuxWideCamera && !receivedFirstFrame) {
            fallbackToDefaultCamera()
        } else {
            fail(CAMERA_UNAVAILABLE)
        }
    }
    private val rotationListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            val display = view.display ?: return
            if (display.displayId == displayId) analysis?.targetRotation = display.rotation
        }
    }

    fun setWideAngle(enabled: Boolean) {
        if (closed.get()) return
        wantWideAngle = enabled
        applyZoom()
    }

    fun updateRotation(rotation: Int) {
        if (closed.get()) return
        analysis?.targetRotation = rotation
    }

    fun start() {
        registry.currentState = Lifecycle.State.CREATED
        // Report asynchronously: start() is called from a Compose effect.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            main.post { fail(PERMISSION_REQUIRED) }
            return
        }
        armFrameTimeout()
        worker.execute {
            if (closed.get()) return@execute
            try {
                landmarker = HandLandmarker.createFromOptions(
                    context,
                    HandLandmarker.HandLandmarkerOptions.builder()
                        .setBaseOptions(
                            BaseOptions.builder()
                                .setModelAssetPath("hand_landmarker.task")
                                .setDelegate(Delegate.CPU)
                                .build(),
                        )
                        .setRunningMode(RunningMode.VIDEO)
                        .setNumHands(2)
                        .build(),
                )
                main.post { openCamera() }
            } catch (e: Exception) {
                main.post { fail(MODEL_UNAVAILABLE, e) }
            } catch (e: LinkageError) {
                main.post { fail(MODEL_UNAVAILABLE, e) }
            }
        }
    }

    private fun openCamera() {
        if (closed.get()) return
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                if (!closed.get()) {
                    try {
                        bind(future.get())
                    } catch (e: Exception) {
                        cameraFailure(e)
                    }
                }
            }, ContextCompat.getMainExecutor(context))
        } catch (e: Exception) {
            cameraFailure(e)
        }
    }

    private fun bind(cameraProvider: ProcessCameraProvider, allowAuxiliaryWide: Boolean = true) {
        val useCase = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            // Keep the default YUV stream; toBitmap converts only the frames we actually analyze.
            .setResolutionSelector(
                ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                ).build(),
            )
            .setTargetRotation(view.display?.rotation ?: Surface.ROTATION_0)
            .build()
        provider = cameraProvider
        analysis = useCase
        if (displayManager == null) {
            displayManager = context.getSystemService(DisplayManager::class.java)?.also {
                it.registerDisplayListener(rotationListener, main)
            }
        }
        useCase.setAnalyzer(worker, ::analyze)
        val auxWide = if (allowAuxiliaryWide) findAuxiliaryWideBackSelector(cameraProvider) else null
        val bound = if (auxWide != null) {
            try {
                usingAuxWideCamera = true
                cameraProvider.bindToLifecycle(this, auxWide, useCase)
            } catch (e: Exception) {
                Log.w(TAG, "Auxiliary wide rear camera unavailable; falling back to default back camera", e)
                usingAuxWideCamera = false
                cameraProvider.unbind(useCase)
                cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, useCase)
            }
        } else {
            usingAuxWideCamera = false
            cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, useCase)
        }
        camera = bound
        lastAppliedZoom = null
        bound.cameraInfo.zoomState.observe(this) { state ->
            if (closed.get() || camera !== bound) return@observe
            applyZoom(state)
            onZoomChanged(state.minZoomRatio, state.zoomRatio)
        }
        bound.cameraInfo.cameraState.observe(this) { state ->
            if (closed.get() || camera !== bound) return@observe
            val error = state.error ?: return@observe
            if (usingAuxWideCamera && !receivedFirstFrame) {
                main.post { fallbackToDefaultCamera() }
                return@observe
            }
            val message = when (error.code) {
                CameraState.ERROR_CAMERA_DISABLED ->
                    "Tabletop camera is disabled. Check Android camera access and permissions."
                CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED ->
                    "Turn off Do Not Disturb to use the tabletop camera."
                else -> CAMERA_UNAVAILABLE
            }
            // Do not unbind inside CameraX's lifecycle dispatch.
            main.post { fail(message, error.cause) }
        }
        registry.currentState = Lifecycle.State.STARTED
    }

    private fun fallbackToDefaultCamera() {
        if (closed.get() || !usingAuxWideCamera) return
        val cameraProvider = provider ?: return fail(CAMERA_UNAVAILABLE)
        usingAuxWideCamera = false
        camera = null
        lastAppliedZoom = null
        analysis?.let { useCase ->
            cleanup { useCase.clearAnalyzer() }
            cleanup { cameraProvider.unbind(useCase) }
        }
        analysis = null
        armFrameTimeout()
        try {
            bind(cameraProvider, allowAuxiliaryWide = false)
        } catch (e: Exception) {
            cameraFailure(e)
        }
    }

    private fun applyZoom(state: ZoomState? = camera?.cameraInfo?.zoomState?.value) {
        val bound = camera ?: return
        val zoom = state ?: return
        val target = if (wantWideAngle) {
            zoom.minZoomRatio.coerceAtMost(1f)
        } else {
            1f.coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio)
        }
        if (lastAppliedZoom != null && abs(lastAppliedZoom!! - target) < 0.01f) return
        lastAppliedZoom = target
        bound.cameraControl.setZoomRatio(target)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun findAuxiliaryWideBackSelector(cameraProvider: ProcessCameraProvider): CameraSelector? {
        val available = cameraProvider.availableCameraInfos
        val defaultInfo = runCatching {
            CameraSelector.DEFAULT_BACK_CAMERA.filter(available).firstOrNull()
        }.getOrNull() ?: return null
        val defaultMinZoom = defaultInfo.zoomState.value?.minZoomRatio ?: 1f
        if (defaultMinZoom < 0.95f) return null
        val defaultFov = horizontalFovScore(defaultInfo) ?: return null
        var bestId: String? = null
        var bestFov = defaultFov * 1.15f
        for (info in available) {
            if (info === defaultInfo || info.lensFacing != CameraSelector.LENS_FACING_BACK) continue
            val fov = horizontalFovScore(info) ?: continue
            if (fov > bestFov) {
                val id = runCatching { Camera2CameraInfo.from(info).cameraId }.getOrNull() ?: continue
                bestFov = fov
                bestId = id
            }
        }
        val chosenId = bestId ?: return null
        return CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .addCameraFilter { infos ->
                infos.filter { runCatching { Camera2CameraInfo.from(it).cameraId }.getOrNull() == chosenId }
            }
            .build()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun horizontalFovScore(info: CameraInfo): Float? = runCatching {
        val c2 = Camera2CameraInfo.from(info)
        val caps = c2.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        if (caps == null || CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in caps) {
            return@runCatching null
        }
        val focals = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val minFocal = focals?.filter { it > 0f }?.minOrNull() ?: return@runCatching null
        val width = sensor?.width?.takeIf { it > 0f } ?: return@runCatching null
        width / minFocal
    }.getOrNull()

    private fun analyze(image: ImageProxy) {
        try {
            // Don't queue more bitmaps if the UI is busy. CameraX drops old sensor frames while
            // this worker is busy; this guard also bounds pending deliveries on the main thread.
            if (closed.get() || deliveryPending.get()) return
            val detector = checkNotNull(landmarker)
            val timestamp = clock.advance(image.imageInfo.timestamp)
            val upright = image.uprightBitmap()
            BitmapImageBuilder(upright).build().use {
                val result = detector.detectForVideo(it, timestamp)
                val hands = result.landmarks().map { hand ->
                    hand.map { point -> Point3(point.x(), point.y(), point.z()) }
                }
                if (closed.get()) return
                // Closing MPImage recycles its wrapped bitmap. Publish a separate immutable copy.
                val bitmap = checkNotNull(upright.copy(Bitmap.Config.ARGB_8888, false))
                val frame = HandsFrame(timestamp, hands)
                deliveryPending.set(true)
                main.post {
                    deliveryPending.set(false)
                    if (!closed.get()) {
                        receivedFirstFrame = true
                        armFrameTimeout()
                        onFrame(bitmap, frame)
                    }
                }
            }
        } catch (e: Exception) {
            main.post { fail("Hand tracking stopped. Reopen the tabletop panel to retry.", e) }
        } catch (e: LinkageError) {
            main.post { fail(MODEL_UNAVAILABLE, e) }
        } finally {
            image.close()
        }
    }

    private fun armFrameTimeout() {
        main.removeCallbacks(frameTimeout)
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS)
    }

    private fun cameraFailure(error: Exception) {
        val permissionDenied = error is SecurityException || error.cause is SecurityException ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        fail(if (permissionDenied) PERMISSION_REQUIRED else CAMERA_UNAVAILABLE, error)
    }

    private fun fail(message: String, error: Throwable? = null) {
        if (closed.get()) return
        if (error != null) Log.w(TAG, message, error)
        close()
        onError(message)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        main.removeCallbacksAndMessages(null)
        cleanup { displayManager?.unregisterDisplayListener(rotationListener) }
        camera = null
        val useCase = analysis
        if (useCase != null) {
            cleanup { useCase.clearAnalyzer() }
            cleanup { provider?.unbind(useCase) }
        }
        cleanup { registry.currentState = Lifecycle.State.DESTROYED }
        // Queue native close after any running detect; never wait for inference on the UI thread.
        worker.execute {
            cleanup { landmarker?.close() }
            landmarker = null
        }
        worker.shutdown()
    }

    private inline fun cleanup(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            Log.w(TAG, "Tabletop camera cleanup failed", e)
        }
    }

    private companion object {
        const val TAG = "TabletopCamera"
        const val FRAME_TIMEOUT_MS = 10_000L
        const val PERMISSION_REQUIRED = "Allow camera access to use tabletop typing."
        const val MODEL_UNAVAILABLE = "Could not load the tabletop hand tracking model."
        const val CAMERA_UNAVAILABLE = "Rear camera unavailable. Close other camera apps and reopen the tabletop panel."
    }
}

/** Capture time in whole milliseconds, strictly increasing for MediaPipe VIDEO mode. */
internal class TrackingVideoClock {
    private var lastMs = -1L

    fun advance(timestampNs: Long): Long {
        lastMs = maxOf(lastMs + 1, TimeUnit.NANOSECONDS.toMillis(timestampNs))
        return lastMs
    }
}

private fun ImageProxy.uprightBitmap(): Bitmap {
    val rotation = imageInfo.rotationDegrees
    val raw = toBitmap()
    if (rotation == 0) return raw
    // ImageInfo gives the clockwise sensor-to-display correction. Do not mirror the rear image.
    val matrix = Matrix().apply { setRotate(rotation.toFloat()) }
    return try {
        Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, false)
    } finally {
        raw.recycle()
    }
}
