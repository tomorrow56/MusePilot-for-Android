package gg.neighbor.musedive.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.session.SessionPhase
import kotlinx.coroutines.delay

/**
 * Crisp pixel-art avatar rendered without interpolation (16x16 logical grid) on the black display.
 */
@Composable
fun MuseFaceCanvas(
    phase: SessionPhase,
    connected: Boolean,
    size: Dp = 88.dp,
    modifier: Modifier = Modifier,
) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(phase) {
        while (true) {
            delay(180L)
            tick = (tick + 1) % 24
        }
    }

    val accent = when {
        phase == SessionPhase.RUNNING -> Color(0xFFFF5B14)
        phase == SessionPhase.WAITING && connected -> Color(0xFF31C66B)
        phase == SessionPhase.WAITING -> Color(0xFFFFC107)
        else -> Color(0xFFE4E4E1)
    }
    val blinking = tick == 22

    Canvas(modifier = modifier.size(size)) {
        val grid = 16
        val cell = this.size.minDimension / grid.toFloat()

        fun px(x: Int, y: Int, w: Int = 1, h: Int = 1, color: Color = accent) {
            drawRect(
                color = color,
                topLeft = Offset(x * cell, y * cell),
                size = Size(w * cell, h * cell),
            )
        }

        // Subtle bob when waiting/running
        val dy = if (phase != SessionPhase.IDLE && (tick % 8) < 4) 0 else 1

        // Head outline (rounded pixel square)
        px(3, 2 + dy, 10, 1, accent)
        px(2, 3 + dy, 1, 9, accent)
        px(13, 3 + dy, 1, 9, accent)
        px(3, 12 + dy, 10, 1, accent)

        // Eyes
        if (blinking) {
            px(5, 6 + dy, 2, 1, accent)
            px(9, 6 + dy, 2, 1, accent)
        } else {
            val eyeShift = if (phase == SessionPhase.RUNNING) ((tick / 3) % 3) - 1 else 0
            px(5 + eyeShift.coerceIn(-1, 1), 5 + dy, 2, 3, accent)
            px(9 + eyeShift.coerceIn(-1, 1), 5 + dy, 2, 3, accent)
        }

        // Mouth
        when (phase) {
            SessionPhase.RUNNING -> {
                val open = (tick % 2) == 0
                px(6, 10 + dy, 4, if (open) 2 else 1, accent)
            }
            SessionPhase.WAITING -> {
                px(6, 10 + dy, 4, 1, accent)
                px(5, 9 + dy, 1, 1, accent)
                px(10, 9 + dy, 1, 1, accent)
            }
            SessionPhase.IDLE -> {
                px(6, 10 + dy, 4, 1, accent)
            }
        }
    }
}
