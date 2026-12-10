package com.darkmodestudio.telezoom.ui

import android.graphics.Bitmap
import android.net.Uri
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.GridOff
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.darkmodestudio.telezoom.camera.Camera2Controller
import com.darkmodestudio.telezoom.camera.GyroStillnessMonitor
import com.darkmodestudio.telezoom.camera.ShutterFloor
import com.darkmodestudio.telezoom.camera.StillnessState
import com.darkmodestudio.telezoom.imaging.CrispLevel
import com.darkmodestudio.telezoom.imaging.SuperResEngine
import com.darkmodestudio.telezoom.storage.MediaSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

private val BgObsidian = Color(0xFF0B0D10)
private val SurfaceGlass = Color(0xCC161A20)
private val AccentCyan = Color(0xFF38BDF8)
private val SteadyGreen = Color(0xFF10B981)
private val HoldAmber = Color(0xFFF59E0B)
private val ShakyRed = Color(0xFFEF4444)

@Composable
fun TeleZoomScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cameraController = remember { Camera2Controller(context) }
    val gyroMonitor = remember { GyroStillnessMonitor(context) }

    val diagnostics by cameraController.diagnostics.collectAsState()
    val stillness by gyroMonitor.state.collectAsState()

    var zoom by remember { mutableFloatStateOf(2f) }
    var burstCount by remember { mutableIntStateOf(6) }
    var shutterFloor by remember { mutableStateOf(ShutterFloor.S_250) }
    var crispLevel by remember { mutableStateOf(CrispLevel.CRISP) }
    var torchOn by remember { mutableStateOf(false) }
    var showGrid by remember { mutableStateOf(true) }

    var isCapturing by remember { mutableStateOf(false) }
    var captureStatus by remember { mutableStateOf("") }
    var captureProgress by remember { mutableFloatStateOf(0f) }

    var lastUri by remember { mutableStateOf<Uri?>(null) }
    var lastThumb by remember { mutableStateOf<Bitmap?>(null) }
    var lastSummary by remember { mutableStateOf("") }
    var focusTapPoint by remember { mutableStateOf<Offset?>(null) }

    DisposableEffect(Unit) {
        gyroMonitor.start()
        onDispose {
            gyroMonitor.stop()
            cameraController.stop()
        }
    }

    val zoomPresets = remember(diagnostics.maxDigitalZoom) {
        listOf(1f, 2f, 3f, 4f, 6f, 8f).filter { it <= diagnostics.maxDigitalZoom + 0.05f }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgObsidian)
    ) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).also { tv ->
                    cameraController.setZoom(zoom)
                    cameraController.setShutterFloor(shutterFloor)
                    cameraController.start(tv)
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(diagnostics.maxDigitalZoom) {
                    detectTransformGestures { _, _, gestureZoom, _ ->
                        if (gestureZoom != 1f) {
                            val next = (zoom * gestureZoom).coerceIn(1f, diagnostics.maxDigitalZoom)
                            zoom = next
                            cameraController.setZoom(next)
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        focusTapPoint = offset
                        val nx = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        val ny = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                        cameraController.triggerFocus(nx, ny)
                        scope.launch {
                            delay(900)
                            focusTapPoint = null
                        }
                    }
                }
        )

        Canvas(modifier = Modifier.fillMaxSize()) {
            if (showGrid) {
                val lineColor = Color.White.copy(alpha = 0.20f)
                val w = size.width
                val h = size.height
                drawLine(lineColor, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = 1.5f)
                drawLine(lineColor, Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), strokeWidth = 1.5f)
                drawLine(lineColor, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = 1.5f)
                drawLine(lineColor, Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), strokeWidth = 1.5f)
            }
            focusTapPoint?.let { pt ->
                drawCircle(
                    color = AccentCyan,
                    radius = 44f,
                    center = pt,
                    style = Stroke(width = 3f)
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(SurfaceGlass)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "TELEZOOM • ${diagnostics.hardwareLevel}",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "YUV ${diagnostics.burstSizeLabel} • ${if (zoom >= 1.95f) "2x Super-Res" else "Multi-Frame"}",
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 11.sp
                    )
                }

                val (pillColor, pillLabel) = when (stillness) {
                    StillnessState.STEADY -> SteadyGreen to "STEADY"
                    StillnessState.HOLD -> HoldAmber to "HOLD"
                    StillnessState.SHAKY -> ShakyRed to "SHAKY"
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(pillColor.copy(alpha = 0.2f))
                        .border(1.dp, pillColor.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(pillColor)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(pillLabel, color = pillColor, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            torchOn = !torchOn
                            cameraController.setTorch(torchOn)
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = if (torchOn) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                            contentDescription = "Torch",
                            tint = if (torchOn) AccentCyan else Color.White
                        )
                    }
                    IconButton(
                        onClick = { showGrid = !showGrid },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = if (showGrid) Icons.Rounded.GridOn else Icons.Rounded.GridOff,
                            contentDescription = "Grid",
                            tint = if (showGrid) AccentCyan else Color.White
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                QuickPill(
                    label = "${burstCount}F Burst",
                    onClick = {
                        burstCount = when (burstCount) {
                            4 -> 6
                            6 -> 8
                            else -> 4
                        }
                    }
                )
                QuickPill(
                    label = "Shutter ${shutterFloor.label}",
                    onClick = {
                        val all = ShutterFloor.entries
                        shutterFloor = all[(shutterFloor.ordinal + 1) % all.size]
                        cameraController.setShutterFloor(shutterFloor)
                    }
                )
                QuickPill(
                    label = crispLevel.label,
                    onClick = {
                        val all = CrispLevel.entries
                        crispLevel = all[(crispLevel.ordinal + 1) % all.size]
                    }
                )
            }
        }

        if (captureStatus.isNotEmpty() || lastSummary.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    text = if (captureStatus.isNotEmpty()) captureStatus else lastSummary,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(SurfaceGlass)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                zoomPresets.forEach { preset ->
                    val selected = abs(zoom - preset) < 0.25f
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) AccentCyan else Color.White.copy(alpha = 0.10f))
                            .clickable {
                                zoom = preset
                                cameraController.setZoom(preset)
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "${preset.toInt()}x",
                            color = if (selected) BgObsidian else Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(Locale.US, "%.1fx", zoom),
                    color = AccentCyan,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.width(42.dp)
                )
                Slider(
                    value = zoom,
                    onValueChange = {
                        zoom = it
                        cameraController.setZoom(it)
                    },
                    valueRange = 1f..diagnostics.maxDigitalZoom,
                    colors = SliderDefaults.colors(
                        thumbColor = AccentCyan,
                        activeTrackColor = AccentCyan,
                        inactiveTrackColor = Color.White.copy(alpha = 0.22f)
                    ),
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = 0.12f))
                        .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                        .clickable(enabled = lastUri != null) {
                            lastUri?.let { MediaSaver.openInGallery(context, it) }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = lastThumb
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Last photo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text("IMG", color = Color.White.copy(alpha = 0.45f), fontSize = 11.sp)
                    }
                }

                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clickable(enabled = !isCapturing) {
                            scope.launch {
                                isCapturing = true
                                captureProgress = 0.05f
                                captureStatus = "Waiting for stillness..."
                                gyroMonitor.awaitStillness(maxWaitMs = 420L)

                                captureStatus = "Capturing $burstCount frames..."
                                val frames = cameraController.captureBurstFrames(burstCount) { got, total ->
                                    captureProgress = 0.08f + 0.32f * (got.toFloat() / total)
                                }
                                if (frames.isEmpty()) {
                                    captureStatus = "Capture failed - try again"
                                    delay(1400)
                                    captureStatus = ""
                                    isCapturing = false
                                    return@launch
                                }

                                captureStatus = "Aligning & merging ${frames.size} frames..."
                                val result = withContext(Dispatchers.Default) {
                                    SuperResEngine.processBurst(
                                        frames = frames,
                                        zoomRatio = zoom,
                                        sensorOrientation = diagnostics.sensorOrientation,
                                        crispLevel = crispLevel
                                    ) { p ->
                                        captureProgress = 0.40f + 0.55f * p
                                    }
                                }

                                val uri = withContext(Dispatchers.IO) {
                                    MediaSaver.saveJpeg(context, result.bitmap, zoom)
                                }
                                lastUri = uri
                                lastThumb = Bitmap.createScaledBitmap(result.bitmap, 160, 160, true)
                                result.bitmap.recycle()
                                captureProgress = 1f
                                captureStatus = ""
                                lastSummary = "Saved ${result.outputWidth}x${result.outputHeight} (${result.usedFrames}/${result.totalFrames} merged in ${result.durationMs}ms)"
                                isCapturing = false
                                delay(3200)
                                lastSummary = ""
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isCapturing) {
                        CircularProgressIndicator(
                            progress = { captureProgress },
                            color = AccentCyan,
                            trackColor = Color.White.copy(alpha = 0.2f),
                            strokeWidth = 4.dp,
                            modifier = Modifier.size(74.dp)
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(CircleShape)
                                .border(3.5.dp, Color.White, CircleShape)
                                .padding(6.dp)
                                .clip(CircleShape)
                                .background(if (stillness == StillnessState.STEADY) AccentCyan else Color.White)
                        )
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (lastUri != null) AccentCyan.copy(alpha = 0.18f)
                            else Color.White.copy(alpha = 0.08f)
                        )
                        .border(
                            1.dp,
                            if (lastUri != null) AccentCyan.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.15f),
                            RoundedCornerShape(14.dp)
                        )
                        .clickable(enabled = lastUri != null) {
                            lastUri?.let { MediaSaver.openInSharpStudio(context, it) }
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = "Sharp Studio",
                        tint = if (lastUri != null) AccentCyan else Color.White.copy(alpha = 0.35f),
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Sharp",
                        color = if (lastUri != null) Color.White else Color.White.copy(alpha = 0.4f),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickPill(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceGlass)
            .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
