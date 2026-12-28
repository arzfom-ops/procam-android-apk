package com.camonpro.studio.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

private val GridLine = Color.White.copy(alpha = 0.32f)
private val LeveledGreen = Color(0xFF32D74B)
private val MeterGreen = Color(0xFF32D74B)
private val MeterAmber = Color(0xFFFFD60A)
private val MeterRed = Color(0xFFFF453A)

/** Rule-of-thirds guide. Draws four hairlines only — no state, no allocations per frame. */
@Composable
fun GridOverlay(enabled: Boolean, modifier: Modifier = Modifier) {
    if (!enabled) return
    Canvas(modifier.fillMaxSize()) {
        val stroke = 1.dp.toPx()
        val width = size.width
        val height = size.height
        for (step in 1..2) {
            val x = width * step / 3f
            drawLine(GridLine, Offset(x, 0f), Offset(x, height), stroke)
            val y = height * step / 3f
            drawLine(GridLine, Offset(0f, y), Offset(width, y), stroke)
        }
    }
}

/**
 * Horizon level driven by the rotation vector sensor (accelerometer fallback). The line rotates
 * with the device and turns green once the roll is within ±[toleranceDeg].
 */
@Composable
fun HorizonLevelOverlay(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    toleranceDeg: Float = 1f
) {
    if (!enabled) return
    val roll = rememberDeviceRoll()
    val animatedRoll by animateFloatAsState(
        targetValue = roll,
        animationSpec = tween(durationMillis = 140),
        label = "horizonRoll"
    )
    val leveled = abs(animatedRoll) <= toleranceDeg
    Canvas(modifier.fillMaxSize()) {
        val centerX = size.width / 2f
        val centerY = size.height / 2f
        val armLength = size.width * 0.28f
        val gap = 18.dp.toPx()
        val lineColor = if (leveled) LeveledGreen else Color.White.copy(alpha = 0.9f)
        rotate(degrees = -animatedRoll, pivot = Offset(centerX, centerY)) {
            drawLine(
                color = lineColor,
                start = Offset(centerX - armLength, centerY),
                end = Offset(centerX - gap, centerY),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
            drawLine(
                color = lineColor,
                start = Offset(centerX + gap, centerY),
                end = Offset(centerX + armLength, centerY),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
        // Fixed centre reference so the eye can judge the rotating line against it.
        drawLine(
            color = Color.White.copy(alpha = 0.45f),
            start = Offset(centerX - gap, centerY),
            end = Offset(centerX + gap, centerY),
            strokeWidth = 1.dp.toPx()
        )
    }
}

/** Segmented green → amber → red microphone meter. */
@Composable
fun AudioLevelBar(
    level: Float,
    modifier: Modifier = Modifier,
    segments: Int = 12
) {
    Canvas(modifier.height(8.dp)) {
        val gap = 2.dp.toPx()
        val segmentWidth = (size.width - gap * (segments - 1)) / segments
        val lit = (level.coerceIn(0f, 1f) * segments).roundToInt()
        val radius = CornerRadius(2.dp.toPx())
        for (index in 0 until segments) {
            val base = when {
                index >= segments - 2 -> MeterRed
                index >= segments - 4 -> MeterAmber
                else -> MeterGreen
            }
            drawRoundRect(
                color = if (index < lit) base else base.copy(alpha = 0.18f),
                topLeft = Offset(index * (segmentWidth + gap), 0f),
                size = Size(segmentWidth, size.height),
                cornerRadius = radius
            )
        }
    }
}

@Composable
fun MicBadge(label: String, usingExternal: Boolean, modifier: Modifier = Modifier) {
    val tint = if (usingExternal) LeveledGreen else Color.White.copy(alpha = 0.8f)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color.Black.copy(alpha = 0.55f))
            .border(1.dp, tint.copy(alpha = 0.45f), RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = "[MIC: $label]",
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/** Roll angle in degrees; registered with SENSOR_DELAY_GAME and unregistered on dispose. */
@Composable
private fun rememberDeviceRoll(): Float {
    val context = LocalContext.current
    var roll by remember { mutableFloatStateOf(0f) }
    DisposableEffect(context) {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = manager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (manager == null || sensor == null) {
            return@DisposableEffect onDispose { }
        }
        val listener = object : SensorEventListener {
            private val rotationMatrix = FloatArray(9)
            private val remappedMatrix = FloatArray(9)
            private val orientation = FloatArray(3)

            override fun onSensorChanged(event: SensorEvent) {
                roll = when (event.sensor.type) {
                    Sensor.TYPE_ROTATION_VECTOR -> {
                        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                        SensorManager.remapCoordinateSystem(
                            rotationMatrix,
                            SensorManager.AXIS_X,
                            SensorManager.AXIS_Z,
                            remappedMatrix
                        )
                        SensorManager.getOrientation(remappedMatrix, orientation)
                        Math.toDegrees(orientation[2].toDouble()).toFloat()
                    }

                    Sensor.TYPE_ACCELEROMETER -> Math.toDegrees(
                        atan2(event.values[0].toDouble(), event.values[1].toDouble())
                    ).toFloat()

                    else -> 0f
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        onDispose { manager.unregisterListener(listener) }
    }
    return roll
}
