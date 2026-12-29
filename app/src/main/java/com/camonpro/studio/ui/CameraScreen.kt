package com.camonpro.studio.ui

import android.view.SurfaceView
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.camonpro.studio.audio.AudioInputState
import com.camonpro.studio.audio.AudioSourceOption
import com.camonpro.studio.camera.AspectRatio
import com.camonpro.studio.camera.CameraUiState
import com.camonpro.studio.camera.CameraViewModel
import com.camonpro.studio.camera.CaptureMode
import com.camonpro.studio.camera.ManualProfile
import com.camonpro.studio.camera.ManualSettings
import com.camonpro.studio.camera.PresetOption
import com.camonpro.studio.camera.PreviewPipeline
import com.camonpro.studio.camera.StabilizationMode
import com.camonpro.studio.camera.formatDuration
import com.camonpro.studio.gl.ColorProfile
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private val RecordingRed = Color(0xFFFF3B30)
private val Scrim = Color.Black.copy(alpha = 0.55f)
private val PanelBackground = Color(0xF2141417)
private val Accent = Color(0xFFF5C518)

/** A quick-zoom chip counts as selected when the live ratio is this close to it. */
private const val ZOOM_CHIP_TOLERANCE = 0.06f

@Composable
fun CameraScreen(viewModel: CameraViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onStart()
                Lifecycle.Event.ON_STOP -> viewModel.onStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onStop()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        val viewfinder = viewfinderModifier(
            ratio = state.aspectRatio.portraitRatio,
            availableWidth = maxWidth,
            availableHeight = maxHeight
        )
        PreviewLayer(state = state, viewModel = viewModel, viewfinder = viewfinder)
        // Pinch-to-zoom sits on top of the preview but below the controls, so the chips and the
        // shutter still receive their taps.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zoomGestures(enabled = state.ready, viewModel = viewModel)
        )
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            GridOverlay(enabled = state.gridEnabled, modifier = viewfinder)
            HorizonLevelOverlay(enabled = state.horizonEnabled, modifier = viewfinder)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
        ) {
            TopBar(state = state, viewModel = viewModel)
            AudioStatusRow(
                viewModel = viewModel,
                gridEnabled = state.gridEnabled,
                horizonEnabled = state.horizonEnabled,
                micSelectEnabled = !state.isRecording,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            Spacer(Modifier.weight(1f))
            // Dark gradient keeps the controls readable over bright preview frames.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.55f),
                                Color.Black.copy(alpha = 0.88f)
                            )
                        )
                    )
                    .padding(top = 28.dp)
            ) {
                if (state.proMode) {
                    ProPanel(
                        state = state,
                        viewModel = viewModel,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                }
                ZoomBar(
                    state = state,
                    viewModel = viewModel,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                Spacer(Modifier.height(6.dp))
                ColorEnginePanel(
                    state = state,
                    viewModel = viewModel,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                Spacer(Modifier.height(8.dp))
                BottomControls(state = state, viewModel = viewModel)
            }
        }

        state.notice?.let { message ->
            NoticeBanner(
                message = message,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.systemBars)
                    .padding(top = 68.dp, start = 16.dp, end = 16.dp)
            )
        }
    }
}

/**
 * Largest centred box with [ratio] (height / width) that fits the screen: the viewfinder
 * rectangle shared by the preview, the rule-of-thirds grid and the horizon level.
 */
private fun viewfinderModifier(ratio: Float, availableWidth: Dp, availableHeight: Dp): Modifier {
    if (ratio <= 0f || availableWidth <= 0.dp || availableHeight <= 0.dp) {
        return Modifier.fillMaxSize()
    }
    val availableAspect = availableWidth.value / availableHeight.value
    return if (availableAspect > ratio) {
        Modifier
            .fillMaxHeight()
            .aspectRatio(ratio)
    } else {
        Modifier
            .fillMaxWidth()
            .aspectRatio(ratio)
    }
}

/**
 * Preview surface for the active pipeline, laid out in the 4:3 / 16:9 viewfinder rectangle. The
 * front camera is mirrored horizontally for a natural selfie preview; the JPEG/MP4 written by
 * Camera2 comes straight from the sensor, so saved files stay un-mirrored.
 */
@Composable
private fun PreviewLayer(
    state: CameraUiState,
    viewModel: CameraViewModel,
    viewfinder: Modifier
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (state.pipeline) {
            PreviewPipeline.GL -> key(PreviewPipeline.GL) {
                GlPreviewLayer(viewModel = viewModel, modifier = viewfinder)
            }

            PreviewPipeline.DIRECT -> key(PreviewPipeline.DIRECT) {
                TexturePreviewLayer(state = state, viewModel = viewModel, modifier = viewfinder)
            }
        }
    }
}

/**
 * SurfaceView fed by [com.camonpro.studio.gl.CameraGlRenderer], sized to the active 4:3 / 16:9
 * viewfinder rectangle. Upright rotation, cover-fit, front mirroring and the gyro-EIS crop all
 * happen inside the shader matrix, so the view itself is never transformed.
 */
@Composable
private fun GlPreviewLayer(viewModel: CameraViewModel, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { context ->
            SurfaceView(context).also { view -> viewModel.attachGlPreview(view) }
        },
        modifier = modifier
    )
}

@Composable
private fun TexturePreviewLayer(
    state: CameraUiState,
    viewModel: CameraViewModel,
    modifier: Modifier = Modifier
) {
    val bufferAspect = state.previewAspect.takeIf { it > 0.01f } ?: (16f / 9f)
    // Same rule as the GL matrix: only the front lens can be mirrored, and only on request.
    val mirror = if (state.isFront && state.mirrorPreview) -1f else 1f
    AndroidView(
        factory = { context ->
            TextureView(context).also { viewModel.attachPreview(it) }
        },
        modifier = modifier
            .clipToBounds()
            .graphicsLayer {
                val viewAspect = if (size.height > 0f) size.width / size.height else bufferAspect
                // Cover: the buffer keeps its aspect and overflows the shorter axis.
                val coverX = if (viewAspect > bufferAspect) 1f else bufferAspect / viewAspect
                val coverY = if (viewAspect > bufferAspect) viewAspect / bufferAspect else 1f
                scaleX = coverX * mirror
                scaleY = coverY
            }
    )
}

@Composable
private fun TopBar(state: CameraUiState, viewModel: CameraViewModel) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f, fill = false)) {
            Text(
                text = if (state.isFront) "KAMERA DEPAN" else "KAMERA BELAKANG",
                style = MaterialTheme.typography.labelLarge,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (state.ready) {
                    "ID ${state.cameraId} · ${state.hardwareLevel} · ${state.aspectRatio.label}"
                } else {
                    "Menyiapkan kamera…"
                },
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 4:3 / 16:9 quick toggle: renegotiates preview, photo and video sizes together.
            AspectRatio.entries.forEach { ratio ->
                PillButton(
                    label = ratio.label,
                    selected = state.aspectRatio == ratio,
                    enabled = state.ready && !state.isRecording && !state.capturingPhoto,
                    onClick = { viewModel.setAspectRatio(ratio) }
                )
            }
            PillButton(
                label = "PRO",
                selected = state.proMode,
                enabled = state.ready,
                selectedColor = Accent,
                onClick = { viewModel.setProMode(!state.proMode) }
            )
            PillButton(
                label = "⇄",
                selected = false,
                enabled = state.ready && !state.isRecording,
                onClick = viewModel::switchCamera
            )
        }
    }
}

/** Mic badge + source picker + live level meter + overlay toggles. */
@Composable
private fun AudioStatusRow(
    viewModel: CameraViewModel,
    gridEnabled: Boolean,
    horizonEnabled: Boolean,
    micSelectEnabled: Boolean,
    modifier: Modifier = Modifier
) {
    val audio by viewModel.audioState.collectAsStateWithLifecycle()
    var menuOpen by remember { mutableStateOf(false) }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Scrim)
                    .clickable(enabled = micSelectEnabled) { menuOpen = true }
                    .padding(start = 4.dp, end = 8.dp, top = 3.dp, bottom = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MicBadge(label = audio.activeLabel, usingExternal = audio.usingExternal)
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "▾",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.8f)
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                AudioSourceOption.entries.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(audioOptionLabel(option, audio)) },
                        onClick = {
                            viewModel.setAudioOption(option)
                            menuOpen = false
                        },
                        trailingIcon = {
                            if (audio.option == option) {
                                Text("✓", color = Color.Black)
                            }
                        }
                    )
                }
            }
        }

        AudioLevelBar(level = audio.level, modifier = Modifier.weight(1f))

        Text(
            text = "${audio.db.roundToInt()} dB",
            style = MaterialTheme.typography.labelSmall,
            color = if (audio.db > -3f) RecordingRed else Color.White.copy(alpha = 0.7f)
        )

        PillButton(
            label = "GRID",
            selected = gridEnabled,
            onClick = viewModel::toggleGrid
        )
        PillButton(
            label = "LEVEL",
            selected = horizonEnabled,
            onClick = viewModel::toggleHorizon
        )
    }
}

private fun audioOptionLabel(option: AudioSourceOption, audio: AudioInputState): String =
    when (option) {
        AudioSourceOption.AUTO ->
            if (audio.externalAvailable) {
                "AUTO (USB: ${audio.externalDeviceName ?: "terdeteksi"})"
            } else {
                "AUTO (internal)"
            }

        AudioSourceOption.USB_EXT -> "USB EXT"
        AudioSourceOption.INTERNAL -> "INTERNAL"
    }

@Composable
private fun BottomControls(state: CameraUiState, viewModel: CameraViewModel) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (state.isRecording) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(
                    Modifier
                        .size(8.dp)
                        .background(RecordingRed, CircleShape)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "REC  ${formatDuration(state.recordingElapsedMs)}",
                    style = MaterialTheme.typography.titleSmall,
                    color = RecordingRed,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        if (state.mode == CaptureMode.VIDEO) {
            PresetRow(
                options = state.presets,
                selectedId = state.selectedPresetId,
                enabled = state.ready && !state.isRecording,
                onSelect = viewModel::selectPreset
            )
            Spacer(Modifier.height(8.dp))
        }

        if (state.stabilizing) {
            StabilizingPill(progress = state.stabilizeProgress)
            Spacer(Modifier.height(8.dp))
        }

        Text(
            text = statusLine(state),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.75f)
        )
        Spacer(Modifier.height(10.dp))

        ModeToggle(
            mode = state.mode,
            enabled = state.ready && !state.isRecording,
            onSelect = viewModel::setMode,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
        Spacer(Modifier.height(12.dp))

        val context = LocalContext.current
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            // Standard camera layout: gallery shortcut left of the shutter, mirror toggle right.
            GalleryThumbnailButton(
                state = state,
                onClick = { viewModel.openLatestCapture(context) },
                modifier = Modifier.align(Alignment.CenterStart)
            )
            ShutterButton(
                state = state,
                onClick = viewModel::onShutterPressed,
                modifier = Modifier.align(Alignment.Center)
            )
            if (state.isFront) {
                MirrorToggle(
                    mirrored = state.mirrorPreview,
                    enabled = state.ready,
                    onToggle = viewModel::toggleMirrorPreview,
                    modifier = Modifier.align(Alignment.CenterEnd)
                )
            }
        }
    }
}

/**
 * Circular shortcut to the newest capture. The thumbnail is decoded by the view model on a
 * background thread; a video carries a play badge, and an empty album keeps a neutral placeholder.
 */
@Composable
private fun GalleryThumbnailButton(
    state: CameraUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val thumbnail = state.latestThumbnail
    Box(
        modifier = modifier
            .size(54.dp)
            .clip(CircleShape)
            .background(Color(0x66000000))
            .border(
                width = 2.dp,
                color = Color.White.copy(alpha = if (thumbnail != null) 0.9f else 0.45f),
                shape = CircleShape
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (thumbnail != null) {
            Image(
                bitmap = thumbnail.asImageBitmap(),
                contentDescription = "Buka galeri",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
            )
        } else {
            Text(
                text = "GALERI",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.6f),
                fontWeight = FontWeight.SemiBold
            )
        }
        if (state.latestCaptureIsVideo && thumbnail != null) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "▶",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White
                )
            }
        }
        if (state.stabilizing) {
            StabilizeRing(progress = state.stabilizeProgress, modifier = Modifier.matchParentSize())
        }
    }
}

/** Progress ring drawn over the gallery button while an `ACTION` clip is being rendered. */
@Composable
private fun StabilizeRing(progress: Float, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = 3.dp.toPx()
        val inset = stroke / 2f
        val diameter = size.minDimension - stroke
        drawCircle(
            color = Accent.copy(alpha = 0.3f),
            radius = diameter / 2f,
            style = Stroke(width = stroke)
        )
        drawArc(
            color = Accent,
            startAngle = -90f,
            sweepAngle = 360f * progress.coerceIn(0f, 1f),
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(diameter, diameter),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
    }
}

/**
 * Compact `Menstabilkan 65%` pill shown while an `ACTION` clip is being warped in the background.
 * The camera is already usable again at this point, so this is informational, not a modal state.
 */
@Composable
private fun StabilizingPill(progress: Float, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color.Black.copy(alpha = 0.7f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier.size(12.dp),
            color = Accent,
            strokeWidth = 2.dp
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "Menstabilkan ${(progress.coerceIn(0f, 1f) * 100f).roundToInt()}%",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/** Flips the selfie preview in place; the recorded frames stay unmirrored either way. */
@Composable
private fun MirrorToggle(
    mirrored: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(if (mirrored) Accent else Color(0x66000000))
                .border(
                    width = 1.5.dp,
                    color = Color.White.copy(alpha = 0.5f),
                    shape = CircleShape
                )
                .clickable(enabled = enabled, onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "⇋",
                style = MaterialTheme.typography.titleMedium,
                color = if (mirrored) Color.Black else Color.White,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = if (mirrored) "MIRROR ON" else "MIRROR",
            style = MaterialTheme.typography.labelSmall,
            color = if (mirrored) Accent else Color.White.copy(alpha = 0.7f)
        )
    }
}

private fun statusLine(state: CameraUiState): String {
    if (!state.ready) return "Menunggu kamera"
    return when (state.mode) {
        CaptureMode.VIDEO -> state.selectedPreset?.resolved?.summary ?: "Preset tidak tersedia"
        CaptureMode.PHOTO -> {
            val photo = state.photoSize
            val base = if (photo != null) "JPEG ${photo.width}×${photo.height}" else "JPEG"
            if (state.supportsRaw) "$base · RAW tersedia" else base
        }
    }
}

// ---------------------------------------------------------------- zoom

/**
 * Pinch-to-zoom on the viewfinder. `detectTransformGestures` only consumes the pointer stream once
 * the touch slop is crossed, so a plain tap still reaches the preview and the buttons above.
 */
private fun Modifier.zoomGestures(enabled: Boolean, viewModel: CameraViewModel): Modifier =
    pointerInput(enabled) {
        if (!enabled) return@pointerInput
        detectTransformGestures { _, _, zoomChange, _ ->
            if (zoomChange != 1f) viewModel.zoomBy(zoomChange)
        }
    }

/**
 * Quick-zoom chips above the controls plus the live ratio, which is what the pinch gesture writes
 * into the view model. `0.6x` appears when the sensor advertises an ultrawide floor *or* when the
 * device hides an ultrawide lens behind an unadvertised camera id (then the chip switches lens).
 */
@Composable
private fun ZoomBar(
    state: CameraUiState,
    viewModel: CameraViewModel,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "ZOOM",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.75f)
        )
        if (!state.zoomAvailable) {
            Text(
                text = "1x · lens tetap",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.5f)
            )
        }
        state.zoomChips.forEach { value ->
            ToggleChip(
                label = formatZoomChip(value),
                selected = abs(state.zoom - value) < ZOOM_CHIP_TOLERANCE,
                enabled = state.ready && state.zoomAvailable,
                onClick = { viewModel.selectZoomChip(value) }
            )
        }
        Spacer(Modifier.weight(1f))
        Text(
            text = formatZoom(state.zoom),
            style = MaterialTheme.typography.labelMedium,
            color = Accent,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

/** `0.6x` / `1x` / `5x` — one decimal only when the ratio needs it. */
private fun formatZoomChip(ratio: Float): String {
    val rounded = (ratio * 10f).roundToInt()
    return if (rounded % 10 == 0) {
        String.format(Locale.US, "%dx", rounded / 10)
    } else {
        String.format(Locale.US, "%.1fx", ratio)
    }
}

/** Live readout while pinching, e.g. `1.0x` / `2.4x`. */
private fun formatZoom(ratio: Float): String = String.format(Locale.US, "%.1fx", ratio)

// ---------------------------------------------------------------- colour engine / stabilisation

/**
 * Colour profile chips plus the OFF / OIS / SMOOTH+ / ACTION stabilisation toggle. All of them work
 * in photo and video mode: the shader grades the preview in both, and the encoder inherits the same
 * look while recording.
 */
@Composable
private fun ColorEnginePanel(
    state: CameraUiState,
    viewModel: CameraViewModel,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ColorProfile.entries.forEach { profile ->
                FilterChip(
                    selected = profile == state.colorProfile,
                    enabled = state.ready,
                    onClick = { viewModel.selectColorProfile(profile) },
                    label = {
                        Text(
                            text = profile.chipLabel,
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = Scrim,
                        labelColor = Color.White,
                        selectedContainerColor = Accent,
                        selectedLabelColor = Color.Black
                    )
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "STAB",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.75f)
            )
            // Four modes no longer fit a narrow phone: the chips scroll, the badge stays pinned.
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val hasHwStab = state.oisAvailable || state.videoStabilizationAvailable
                StabilizationMode.entries.forEach { mode ->
                    val chipEnabled = state.ready && (mode != StabilizationMode.OIS || hasHwStab)
                    // The front lens has no OIS on the CM7; say so instead of offering a dead chip.
                    val label =
                        if (mode == StabilizationMode.OIS && !hasHwStab) "NO-HW" else mode.chipLabel
                    ToggleChip(
                        label = label,
                        selected = state.stabilization == mode && chipEnabled,
                        enabled = chipEnabled,
                        onClick = { viewModel.selectStabilization(mode) }
                    )
                }
            }
            Text(
                text = engineBadge(state),
                style = MaterialTheme.typography.labelSmall,
                color = Accent,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun engineBadge(state: CameraUiState): String {
    if (state.pipeline == PreviewPipeline.DIRECT) return "GL OFF · surface langsung"
    val hardware = when {
        // ACTION records raw frames with the lens stabiliser on and warps them afterwards.
        state.stabilization.usesPostProcessStabilization && state.oisAvailable -> "OIS"
        // API 33 preview stabilization stabilises preview and recording together; the gyro layer
        // then only trims the residual (see StabilizerAssist).
        state.previewStabilizationAvailable && state.stabilization.usesRealtimeGyroEis -> "PSTAB"
        state.oisAvailable -> "OIS"
        state.videoStabilizationAvailable -> "VSTAB"
        else -> "NO-HW"
    }
    val software = when {
        // The offline pass crops adaptively (15–26 %), so no fixed number is advertised here.
        state.stabilization.usesPostProcessStabilization -> "+EIS POST"
        state.stabilization.usesRealtimeGyroEis -> "+EIS"
        else -> ""
    }
    return "GL · ${state.colorProfile.chipLabel} · $hardware$software"
}

// ---------------------------------------------------------------- PRO panel

@Composable
private fun ProPanel(
    state: CameraUiState,
    viewModel: CameraViewModel,
    modifier: Modifier = Modifier
) {
    val manual = state.manual
    val profile = state.profile

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(PanelBackground)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ValueChip("EV", formatEv(manual.ev))
            ValueChip("ISO", manual.iso.toString())
            ValueChip("S", formatShutter(manual.shutterNanos))
            ValueChip("F", if (manual.manualFocus) formatFocus(manual.focusDistance) else "AF")
        }
        Spacer(Modifier.height(6.dp))

        if (profile.manualSensor) {
            ManualSlider(
                label = "EV",
                valueText = formatEv(manual.ev),
                fraction = evFraction(manual, profile),
                onChange = { viewModel.setExposureCompensation(evFromFraction(it, profile)) }
            )
            ManualSlider(
                label = "ISO",
                valueText = manual.iso.toString(),
                fraction = logFraction(
                    manual.iso.toFloat(),
                    profile.isoRange.first.toFloat(),
                    profile.isoRange.last.toFloat()
                ),
                onChange = {
                    viewModel.setIso(
                        logValue(
                            it,
                            profile.isoRange.first.toFloat(),
                            profile.isoRange.last.toFloat()
                        ).roundToInt()
                    )
                }
            )
            ManualSlider(
                label = "SHUTTER",
                valueText = formatShutter(manual.shutterNanos),
                fraction = logFraction(
                    manual.shutterNanos.toFloat(),
                    profile.shutterRange.first.toFloat(),
                    profile.shutterRange.last.toFloat()
                ),
                onChange = {
                    viewModel.setShutterNanos(
                        logValue(
                            it,
                            profile.shutterRange.first.toFloat(),
                            profile.shutterRange.last.toFloat()
                        ).toLong()
                    )
                }
            )
            if (manual.manualFocus) {
                ManualSlider(
                    label = "FOCUS",
                    valueText = formatFocus(manual.focusDistance),
                    fraction = focusFraction(manual, profile),
                    onChange = {
                        viewModel.setFocusDistance(it.coerceIn(0f, 1f) * profile.minFocusDistance)
                    }
                )
            }
        } else {
            Text(
                text = "Sensor ini tidak mendukung ISO/shutter manual (butuh MANUAL_SENSOR).",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.6f)
            )
        }

        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToggleChip(
                label = "AE/AF LOCK",
                selected = manual.aeLock,
                enabled = !manual.isPro && profile.aeLockAvailable,
                onClick = viewModel::toggleAeLock
            )
            ToggleChip(
                label = "AWB LOCK",
                selected = manual.awbLock,
                enabled = profile.awbLockAvailable,
                onClick = viewModel::toggleAwbLock
            )
            ToggleChip(
                label = "MF",
                selected = manual.manualFocus,
                enabled = profile.supportsFocus,
                onClick = viewModel::toggleManualFocus
            )
        }
    }
}

@Composable
private fun ValueChip(label: String, value: String) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.5f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ManualSlider(
    label: String,
    valueText: String,
    fraction: Float,
    onChange: (Float) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            modifier = Modifier.width(58.dp),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.55f)
        )
        Slider(
            value = fraction.coerceIn(0f, 1f),
            onValueChange = onChange,
            modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.22f)
            )
        )
        Text(
            text = valueText,
            modifier = Modifier.width(62.dp),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun ToggleChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val background = when {
        selected -> Accent
        enabled -> Color.White.copy(alpha = 0.1f)
        else -> Color.White.copy(alpha = 0.04f)
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(background)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = when {
                !enabled -> Color.White.copy(alpha = 0.3f)
                selected -> Color.Black
                else -> Color.White.copy(alpha = 0.85f)
            },
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
        )
    }
}

private fun evFraction(manual: ManualSettings, profile: ManualProfile): Float {
    val span = profile.evMax - profile.evMin
    return if (span <= 0f) 0f else ((manual.ev - profile.evMin) / span).coerceIn(0f, 1f)
}

private fun evFromFraction(fraction: Float, profile: ManualProfile): Float {
    val raw = profile.evMin + fraction.coerceIn(0f, 1f) * (profile.evMax - profile.evMin)
    val step = profile.evStep.takeIf { it > 0f } ?: 0.1f
    return (raw / step).roundToInt() * step
}

private fun focusFraction(manual: ManualSettings, profile: ManualProfile): Float =
    if (profile.minFocusDistance <= 0f) {
        0f
    } else {
        (manual.focusDistance / profile.minFocusDistance).coerceIn(0f, 1f)
    }

private fun logFraction(value: Float, min: Float, max: Float): Float {
    if (max <= min || value <= 0f) return 0f
    return (ln(value.coerceIn(min, max) / min) / ln(max / min)).coerceIn(0f, 1f)
}

private fun logValue(fraction: Float, min: Float, max: Float): Float =
    if (max <= min) min else min * (max / min).pow(fraction.coerceIn(0f, 1f))

private fun formatEv(ev: Float): String =
    if (ev == 0f) "0.0" else String.format(Locale.US, "%+.1f", ev)

private fun formatShutter(nanos: Long): String {
    if (nanos <= 0L) return "-"
    return if (nanos >= 1_000_000_000L) {
        String.format(Locale.US, "%.1fs", nanos / 1_000_000_000.0)
    } else {
        val denominator = (1_000_000_000.0 / nanos).roundToInt().coerceAtLeast(1)
        "1/$denominator"
    }
}

private fun formatFocus(diopters: Float): String =
    if (diopters <= 0.001f) "∞" else String.format(Locale.US, "%.2fm", 1f / diopters)

// ---------------------------------------------------------------- shared widgets

@Composable
private fun PillButton(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    selectedColor: Color = Color.White,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) selectedColor else Scrim)
            .border(
                width = 1.dp,
                color = if (selected) Color.Transparent else Color.White.copy(alpha = 0.3f),
                shape = RoundedCornerShape(50)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) Color.Black else Color.White,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
        )
    }
}

@Composable
private fun PresetRow(
    options: List<PresetOption>,
    selectedId: String,
    enabled: Boolean,
    onSelect: (com.camonpro.studio.camera.VideoPreset) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { option ->
            val selected = option.preset.id == selectedId
            FilterChip(
                selected = selected,
                enabled = enabled,
                onClick = { onSelect(option.preset) },
                label = {
                    val suffix = if (option.resolved.degraded) " →${option.resolved.fps}" else ""
                    Text(
                        text = option.preset.chipLabel + suffix,
                        style = MaterialTheme.typography.labelMedium
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = Scrim,
                    labelColor = Color.White,
                    selectedContainerColor = Color.White,
                    selectedLabelColor = Color.Black
                )
            )
        }
    }
}

@Composable
private fun ModeToggle(
    mode: CaptureMode,
    enabled: Boolean,
    onSelect: (CaptureMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Scrim)
            .padding(3.dp)
    ) {
        ModeTab("FOTO", mode == CaptureMode.PHOTO, enabled) { onSelect(CaptureMode.PHOTO) }
        ModeTab("VIDEO", mode == CaptureMode.VIDEO, enabled) { onSelect(CaptureMode.VIDEO) }
    }
}

@Composable
private fun ModeTab(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) Color.White else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) Color.Black else Color.White,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
        )
    }
}

@Composable
private fun ShutterButton(
    state: CameraUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isVideo = state.mode == CaptureMode.VIDEO
    val innerColor = when {
        state.isRecording -> RecordingRed
        isVideo -> RecordingRed
        else -> Color.White
    }
    Box(
        modifier = modifier
            .size(78.dp)
            .clip(CircleShape)
            .border(3.dp, Color.White.copy(alpha = 0.9f), CircleShape)
            .clickable(enabled = state.ready, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(if (state.isRecording) 32.dp else 62.dp)
                .clip(if (state.isRecording) RoundedCornerShape(8.dp) else CircleShape)
                .background(innerColor)
        )
        if (state.capturingPhoto) {
            CircularProgressIndicator(
                modifier = Modifier.size(34.dp),
                color = Color.Black,
                strokeWidth = 3.dp
            )
        }
    }
}

@Composable
private fun NoticeBanner(message: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xE6202024))
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = Color.White
        )
    }
}
