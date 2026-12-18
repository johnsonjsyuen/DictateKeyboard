package dev.patrickgold.florisboard.tabletop

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import androidx.core.content.FileProvider
import dev.patrickgold.florisboard.editorInstance
import dev.patrickgold.florisboard.ime.ImeUiMode
import dev.patrickgold.florisboard.ime.editor.FlorisEditorInfo
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import dev.patrickgold.florisboard.ime.keyboard.FlorisImeSizing
import dev.patrickgold.florisboard.ime.window.LocalWindowController
import dev.patrickgold.florisboard.keyboardManager
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.roundToInt

internal const val SHARE_TTL_MS = 15 * 60 * 1000L
private const val HIT_FLASH_MS = 650L
private const val RECORD_COUNTDOWN_SECONDS = 3

private var discardPractice: (() -> Unit)? = null

fun stopTabletopSession() {
    stopTabletopCamera()
    discardPractice?.invoke()
    discardPractice = null
}

private val Ink = Color(0xff101820)
private val Scrim = Color(0xaa101820)
private val Mint = Color(0xff7ce8ca)
private val MintPill = Color(0x337ce8ca)
private val Coral = Color(0xffff9787)
private val CoralPill = Color(0x33ff9787)
private val Amber = Color(0xffffd166)
private val Cyan = Color(0xff7ad7f0)

private fun FlorisEditorInfo.permitsCamera() = !isRawInputEditor &&
    base.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING == 0 &&
    inputAttributes.variation !in setOf(
        InputAttributes.Variation.PASSWORD,
        InputAttributes.Variation.VISIBLE_PASSWORD,
        InputAttributes.Variation.WEB_PASSWORD,
    )

@Composable
private fun Action(
    label: String,
    color: Color = Mint,
    pillColor: Color? = null,
    onClick: () -> Unit,
) {
    val pillModifier = if (pillColor != null) {
        Modifier
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(pillColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    } else {
        Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp)
    }
    Text(
        text = label,
        color = color,
        fontSize = 13.sp,
        fontWeight = if (pillColor != null) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        modifier = pillModifier,
    )
}

@Composable
fun TabletopEntry() {
    val context = LocalContext.current
    val keyboard by context.keyboardManager()
    val editor by context.editorInstance()
    val info by editor.activeInfoFlow.collectAsState()
    val state by keyboard.activeState.collectAsState()
    if (!info.permitsCamera() || state.isIncognitoMode) return
    Row(Modifier.fillMaxWidth().background(Ink), horizontalArrangement = Arrangement.Center) {
        Action("Tabletop  ·  Rear camera") { keyboard.activeState.imeUiMode = ImeUiMode.TABLETOP }
    }
}

@Composable
fun TabletopPanel() {
    val context = LocalContext.current
    val windowController = LocalWindowController.current
    val keyboard by context.keyboardManager()
    val editor by context.editorInstance()
    val info by editor.activeInfoFlow.collectAsState()
    val state by keyboard.activeState.collectAsState()
    val rootInsets by windowController.activeRootInsets.collectAsState()
    val lock = remember { context.getSystemService(KeyguardManager::class.java) }
    val panelHeight = computeTabletopPanelHeightDp(
        rootWidthDp = rootInsets.boundsDp.width.value,
        rootHeightDp = rootInsets.boundsDp.height.value,
        defaultPanelHeightDp = FlorisImeSizing.panelUiHeight().value,
    ).dp
    fun exit() {
        stopTabletopSession()
        keyboard.activeState.imeUiMode = ImeUiMode.TEXT
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = exit()
        }
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        onDispose { context.unregisterReceiver(receiver) }
    }

    Box(Modifier.fillMaxWidth().height(panelHeight).background(Ink)) {
        if (!info.permitsCamera() || state.isIncognitoMode || lock.isKeyguardLocked) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Action("Camera unavailable here · Back to keys", onClick = ::exit)
            }
        } else if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Action("Back to keys", onClick = ::exit)
                Text("Track your hands locally. Only practice recording saves frames.",
                    Modifier.padding(16.dp), color = Color.White)
                Action("Allow rear camera") {
                    exit()
                    context.startActivity(Intent(context, CameraPermissionActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        } else {
            LivePanel(::exit) { key ->
                if (keyboard.activeState.imeUiMode == ImeUiMode.TABLETOP &&
                    !keyboard.activeState.isIncognitoMode && editor.activeInfo === info &&
                    info.permitsCamera() && !lock.isKeyguardLocked
                ) editor.commitTextRaw(key.toString())
            }
        }
    }
}

private enum class CaptureMode { IDLE, COUNTDOWN, RECORDING, SAVING, REVIEW }
private val prompts = listOf("asdf jkl", "the quick brown fox", "jump over lazy dogs", "Hover without tapping")

private fun formatKeyLabel(key: Char): String = if (key == ' ') "␣" else key.uppercase()

@Composable
private fun LivePanel(exit: () -> Unit, insert: (Char) -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val recognizer = remember { TapRecognizer() }
    val recorder = remember { PracticeRecorder(context) }
    var liveInput by remember { mutableStateOf(false) }
    var captureMode by remember { mutableStateOf(CaptureMode.IDLE) }
    var preview by remember { mutableStateOf<Pair<Bitmap, HandsFrame>?>(null) }
    var feedback by remember { mutableStateOf(TapFeedback()) }
    var message by remember { mutableStateOf<String?>(null) }
    var typed by remember { mutableStateOf("") }
    var tapCount by remember { mutableIntStateOf(0) }
    var lastHitKey by remember { mutableStateOf<Char?>(null) }
    var lastHitElapsedMs by remember { mutableLongStateOf(0L) }
    var nowElapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var prompt by remember { mutableIntStateOf(0) }
    var countdown by remember { mutableIntStateOf(RECORD_COUNTDOWN_SECONDS) }
    var seconds by remember { mutableIntStateOf(15) }
    var clip by remember { mutableStateOf<File?>(null) }
    var wideAngle by remember { mutableStateOf(true) }
    var minZoom by remember { mutableFloatStateOf(1f) }
    var activeZoom by remember { mutableFloatStateOf(1f) }
    var fillViewport by remember { mutableStateOf(true) }

    DisposableEffect(recorder) {
        val discard: () -> Unit = {
            recorder.close()
            clip?.delete()
            clip = null
        }
        discardPractice = discard
        onDispose {
            if (discardPractice === discard) discardPractice = null
            discard()
        }
    }

    fun stopRecording() {
        if (captureMode != CaptureMode.RECORDING) return
        captureMode = CaptureMode.SAVING
        recorder.stop { result ->
            clip = result.getOrNull()
            captureMode = if (clip == null) CaptureMode.IDLE else CaptureMode.REVIEW
            if (clip == null) message = "Could not save practice. Check free space."
        }
    }

    LaunchedEffect(captureMode) {
        when (captureMode) {
            CaptureMode.COUNTDOWN -> {
                while (countdown > 0) {
                    delay(1000)
                    countdown--
                }
                if (captureMode == CaptureMode.COUNTDOWN) {
                    typed = ""
                    tapCount = 0
                    lastHitKey = null
                    seconds = 15
                    recognizer.awaitRelease()
                    recorder.start(prompts[prompt])
                    captureMode = CaptureMode.RECORDING
                }
            }
            CaptureMode.RECORDING -> {
                while (seconds > 0) {
                    delay(1000)
                    seconds--
                }
                stopRecording()
            }
            else -> Unit
        }
    }

    if (message == null && captureMode != CaptureMode.REVIEW && captureMode != CaptureMode.SAVING) {
        TrackingCamera(
            wideAngle = wideAngle,
            onZoomChanged = { min, active ->
                minZoom = min
                activeZoom = active
            },
            onFrame = { bitmap, frame ->
                val key = recognizer.accept(frame, bitmap.width.toFloat() / bitmap.height)
                nowElapsedMs = SystemClock.elapsedRealtime()
                feedback = recognizer.feedback
                preview = bitmap to frame
                if (captureMode == CaptureMode.RECORDING) recorder.append(bitmap, frame, key)
                if (key != null) {
                    typed = (typed + key).takeLast(24)
                    tapCount++
                    lastHitKey = key
                    lastHitElapsedMs = nowElapsedMs
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (liveInput && captureMode == CaptureMode.IDLE) insert(key)
                }
            },
            onError = {
                message = it
                if (captureMode == CaptureMode.RECORDING) stopRecording() else captureMode = CaptureMode.IDLE
                typed = ""
            },
        )
    }

    val current = preview
    val hitAgeMs = if (lastHitKey != null) (nowElapsedMs - lastHitElapsedMs).coerceAtLeast(0L) else Long.MAX_VALUE
    val hitFlashFraction = if (lastHitKey != null && hitAgeMs < HIT_FLASH_MS) {
        1f - (hitAgeMs.toFloat() / HIT_FLASH_MS)
    } else {
        0f
    }
    val modePrefix = if (liveInput) "Live typing" else "Drill mode"
    val status = when {
        message != null -> message.orEmpty()
        captureMode == CaptureMode.REVIEW -> "Practice saved locally · Share or discard before leaving"
        captureMode == CaptureMode.SAVING -> "Finishing practice…"
        captureMode == CaptureMode.COUNTDOWN -> "Place both hands on table · Recording starts in ${countdown}s"
        current == null -> "Starting rear camera…"
        current.second.hands.size != 2 ->
            feedback.calibrationHint ?: "Fit both hands in view · Fingers pointing up"
        !recognizer.ready -> {
            val pct = (100 * recognizer.progress).toInt()
            val hint = feedback.calibrationHint
            if (hint != null) "$modePrefix · $hint ($pct%)"
            else "$modePrefix · Hover ASDF JKL; · $pct%"
        }
        hitFlashFraction > 0f && lastHitKey != null ->
            "$modePrefix · ✓ Registered ${formatKeyLabel(lastHitKey!!)} (#$tapCount)"
        feedback.pressed && feedback.targetKey != null ->
            "$modePrefix · Pressing ${formatKeyLabel(feedback.targetKey!!)} — lift to type"
        feedback.note != null -> "$modePrefix · ${feedback.note}"
        liveInput -> "Live typing active · Tap and lift"
        else -> "Drill mode · Tap any key to test (tap Exit drill to type)"
    }
    val statusColor = when {
        message != null -> Coral
        hitFlashFraction > 0f -> Mint
        feedback.pressed -> Amber
        feedback.note != null && recognizer.ready -> Coral
        liveInput && recognizer.ready -> Mint
        else -> Color.White
    }

    Box(Modifier.fillMaxSize()) {
        if (current != null) {
            HandPreview(
                bitmap = current.first,
                frame = current.second,
                keys = recognizer.keys,
                feedback = feedback,
                lastHitKey = if (hitFlashFraction > 0f) lastHitKey else null,
                hitFlashFraction = hitFlashFraction,
                fillViewport = fillViewport,
            )
        } else {
            Text(
                status,
                color = Color.White,
                fontSize = 14.sp,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 16.dp),
            )
        }

        Column(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Scrim)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
        ) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Action("‹ Keys", onClick = exit)
                when (captureMode) {
                    CaptureMode.IDLE -> if (message == null) {
                        if (liveInput) {
                            Action("Drill mode", color = Coral, pillColor = CoralPill) {
                                liveInput = false
                                typed = ""
                                tapCount = 0
                                lastHitKey = null
                            }
                        } else {
                            Action("Exit drill · Type", color = Mint, pillColor = MintPill) {
                                recognizer.awaitRelease()
                                liveInput = true
                                typed = ""
                                tapCount = 0
                                lastHitKey = null
                            }
                        }
                        if (!liveInput && preview != null) {
                            Action("Record 15s", Coral) {
                                countdown = RECORD_COUNTDOWN_SECONDS
                                captureMode = CaptureMode.COUNTDOWN
                            }
                            Action("Next drill") { prompt = (prompt + 1) % prompts.size }
                        }
                        Action("Reset") {
                            recognizer.reset()
                            feedback = TapFeedback()
                            typed = ""
                            tapCount = 0
                            lastHitKey = null
                        }
                    }
                    CaptureMode.COUNTDOWN -> Action("Starting in ${countdown}s · Cancel", Coral) {
                        captureMode = CaptureMode.IDLE
                    }
                    CaptureMode.RECORDING -> Action("● Recording  ${seconds}s · Stop", Coral, onClick = ::stopRecording)
                    CaptureMode.SAVING -> Text("Saving…", color = Color.White, modifier = Modifier.padding(horizontal = 12.dp))
                    CaptureMode.REVIEW -> {
                        Action("Share ZIP") {
                            val file = clip ?: return@Action
                            runCatching { share(context, file) }.onSuccess {
                                // The chooser may be cancelled. Bound retention either way.
                                Handler(Looper.getMainLooper()).postDelayed({ file.delete() }, SHARE_TTL_MS)
                                clip = null
                                exit()
                            }.onFailure { message = "Could not open Android sharing." }
                        }
                        Action("Delete", Coral) {
                            clip?.delete()
                            clip = null
                            preview = null
                            recognizer.reset()
                            feedback = TapFeedback()
                            captureMode = CaptureMode.IDLE
                        }
                    }
                }
                if (message == null && captureMode == CaptureMode.IDLE) {
                    if (minZoom < 0.95f) {
                        val label = if (wideAngle) "${formatZoomRatio(activeZoom)}×" else "1×"
                        Action(label) {
                            wideAngle = !wideAngle
                            recognizer.reset()
                            feedback = TapFeedback()
                            typed = ""
                        }
                    }
                    Action(if (fillViewport) "Fill" else "Fit") {
                        fillViewport = !fillViewport
                    }
                }
            }
            if (current != null || message != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = status,
                        color = statusColor,
                        fontSize = 12.sp,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    if (recognizer.ready && captureMode != CaptureMode.REVIEW && captureMode != CaptureMode.SAVING) {
                        PressGauge(
                            ratio = feedback.pressRatio,
                            targetKey = feedback.targetKey,
                            pressed = feedback.pressed,
                        )
                    }
                }
            }
            if (current != null && !recognizer.ready && captureMode != CaptureMode.REVIEW && captureMode != CaptureMode.SAVING) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x33ffffff)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(recognizer.progress.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .background(Mint),
                    )
                }
            }
        }

        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Scrim)
                .navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            val bottomText = when {
                liveInput && typed.isEmpty() -> "Live typing ready · Tap any key"
                liveInput -> "Typed: $typed"
                typed.isEmpty() -> "${prompts[prompt]}   ·   No taps yet"
                else -> "${prompts[prompt]}   →   $typed"
            }
            Text(
                text = bottomText,
                color = if (typed.isEmpty()) Color(0xccffffff) else Mint,
                fontSize = 14.sp,
                maxLines = 1,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (tapCount > 0 && lastHitKey != null) {
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "${formatKeyLabel(lastHitKey!!)} · $tapCount",
                    color = Ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (hitFlashFraction > 0f) Mint else Color(0xff9ee8d4))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun PressGauge(
    ratio: Float,
    targetKey: Char?,
    pressed: Boolean,
) {
    val fill = ratio.coerceIn(0f, 1f)
    val barColor = when {
        pressed -> Mint
        fill >= 0.4f -> Amber
        else -> Cyan
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(start = 8.dp),
    ) {
        if (targetKey != null) {
            Text(
                text = formatKeyLabel(targetKey),
                color = if (pressed) Ink else Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (pressed) Mint else Color(0x44ffffff))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
            Spacer(Modifier.width(6.dp))
        }
        Box(
            Modifier
                .width(46.dp)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color(0x33ffffff)),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(fill)
                    .fillMaxHeight()
                    .background(barColor),
            )
        }
    }
}

private fun share(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.tabletop", file)
    val send = Intent(Intent.ACTION_SEND).setType("application/zip")
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share practice frames")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

@Composable
private fun HandPreview(
    bitmap: Bitmap,
    frame: HandsFrame,
    keys: Map<Char, Point3>,
    feedback: TapFeedback,
    lastHitKey: Char?,
    hitFlashFraction: Float,
    fillViewport: Boolean,
) {
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f, 0f, 1f, android.graphics.Color.BLACK)
    } }
    Canvas(Modifier.fillMaxSize().clipToBounds()) {
        val viewport = computeViewport(bitmap.width, bitmap.height, size.width, size.height, fillViewport)
        drawImage(
            image = bitmap.asImageBitmap(),
            dstOffset = IntOffset(viewport.offsetX.roundToInt(), viewport.offsetY.roundToInt()),
            dstSize = IntSize(viewport.drawWidth.roundToInt(), viewport.drawHeight.roundToInt()),
        )
        fun Point3.at(): Offset {
            val (px, py) = viewport.map(x, y)
            return Offset(px, py)
        }
        for (hand in frame.hands) {
            for (i in 1..20) {
                val parent = if (i % 4 == 1) 0 else i - 1
                drawLine(Mint, hand[parent].at(), hand[i].at(), 1.5.dp.toPx())
                if (i % 4 == 0) drawCircle(Coral, 3.5.dp.toPx(), hand[i].at())
            }
        }
        val keyRadius = minOf(15.dp.toPx(), viewport.drawWidth / 28f)
        paint.textSize = minOf(15.dp.toPx(), viewport.drawWidth / 22f)
        for ((key, center) in keys) {
            val pos = center.at()
            val isFlashing = key == lastHitKey && hitFlashFraction > 0f
            val isTargeted = key == feedback.targetKey
            val fillColor = when {
                isFlashing -> Mint.copy(alpha = 0.35f + 0.45f * hitFlashFraction)
                isTargeted && feedback.pressed -> Amber.copy(alpha = 0.55f)
                isTargeted -> Cyan.copy(alpha = 0.25f)
                else -> Color(0x55101820)
            }
            val strokeColor = when {
                isFlashing -> Mint
                isTargeted && feedback.pressed -> Amber
                isTargeted -> Cyan
                else -> Color(0x55ffffff)
            }
            val radius = if (isFlashing) keyRadius * (1f + 0.3f * hitFlashFraction) else keyRadius
            drawCircle(fillColor, radius, pos)
            drawCircle(
                color = strokeColor,
                radius = radius,
                center = pos,
                style = Stroke(width = if (isFlashing || isTargeted) 2.dp.toPx() else 1.dp.toPx()),
            )
            paint.color = if (isFlashing || (isTargeted && feedback.pressed)) {
                android.graphics.Color.BLACK
            } else {
                android.graphics.Color.WHITE
            }
            drawContext.canvas.nativeCanvas.drawText(
                formatKeyLabel(key),
                pos.x,
                pos.y + paint.textSize / 3,
                paint,
            )
        }
        val activeTip = feedback.activeTip
        if (activeTip != null && feedback.pressRatio > 0f) {
            val tipPos = activeTip.at()
            val ringRadius = 11.dp.toPx()
            val sweep = 360f * feedback.pressRatio.coerceIn(0f, 1f)
            val ringColor = if (feedback.pressed) Mint else Amber
            drawCircle(Color(0x44000000), ringRadius, tipPos, style = Stroke(width = 3.dp.toPx()))
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = Offset(tipPos.x - ringRadius, tipPos.y - ringRadius),
                size = Size(ringRadius * 2f, ringRadius * 2f),
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
            )
        }
    }
}
