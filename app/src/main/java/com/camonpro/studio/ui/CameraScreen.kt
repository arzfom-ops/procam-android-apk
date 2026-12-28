package com.camonpro.studio.ui

import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.camonpro.studio.camera.CameraUiState
import com.camonpro.studio.camera.CameraViewModel
import com.camonpro.studio.camera.CaptureMode
import com.camonpro.studio.camera.PresetOption
import com.camonpro.studio.camera.formatDuration

private val RecordingRed = Color(0xFFFF3B30)
private val Scrim = Color.Black.copy(alpha = 0.55f)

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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        PreviewLayer(state = state, viewModel = viewModel)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
        ) {
            TopBar(state = state, onSwitchCamera = viewModel::switchCamera)
            Spacer(Modifier.weight(1f))
            BottomControls(state = state, viewModel = viewModel)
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
 * TextureView sized to the camera buffer aspect ratio, then uniformly scaled up to cover the
 * screen. Uniform scaling keeps the image undistorted (no stretching) while still filling the
 * display.
 */
@Composable
private fun PreviewLayer(state: CameraUiState, viewModel: CameraViewModel) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        val aspect = state.previewAspect.takeIf { it > 0.01f } ?: (16f / 9f)
        val containerWidth = maxWidth.value
        val containerHeight = maxHeight.value
        val containerAspect = if (containerHeight > 0f) containerWidth / containerHeight else aspect

        val fitWidth: Float
        val fitHeight: Float
        if (containerAspect > aspect) {
            fitHeight = containerHeight
            fitWidth = containerHeight * aspect
        } else {
            fitWidth = containerWidth
            fitHeight = containerWidth / aspect
        }
        val cover = maxOf(
            containerWidth / fitWidth.coerceAtLeast(1f),
            containerHeight / fitHeight.coerceAtLeast(1f)
        )

        AndroidView(
            factory = { context ->
                TextureView(context).also { viewModel.attachPreview(it) }
            },
            modifier = Modifier
                .align(Alignment.Center)
                .size(width = fitWidth.dp, height = fitHeight.dp)
                .graphicsLayer {
                    scaleX = cover
                    scaleY = cover
                }
        )
    }
}

@Composable
private fun TopBar(state: CameraUiState, onSwitchCamera: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(
                text = if (state.isFront) "KAMERA DEPAN" else "KAMERA BELAKANG",
                style = MaterialTheme.typography.labelLarge,
                color = Color.White,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = if (state.ready) {
                    "ID ${state.cameraId} · ${state.hardwareLevel}"
                } else {
                    "Menyiapkan kamera…"
                },
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.7f)
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Scrim)
                .border(1.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(50))
                .clickable(enabled = state.ready && !state.isRecording, onClick = onSwitchCamera)
                .padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Text(
                text = "⇄  GANTI",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White
            )
        }
    }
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

        Text(
            text = statusLine(state),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.75f)
        )
        Spacer(Modifier.height(14.dp))

        Box(modifier = Modifier.fillMaxWidth()) {
            ModeToggle(
                mode = state.mode,
                enabled = state.ready && !state.isRecording,
                onSelect = viewModel::setMode,
                modifier = Modifier.align(Alignment.CenterStart)
            )
            ShutterButton(
                state = state,
                onClick = viewModel::onShutterPressed,
                modifier = Modifier.align(Alignment.Center)
            )
        }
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
