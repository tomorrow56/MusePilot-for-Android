package gg.neighbor.musedive.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
data class InstrumentColors(
    val paper: Color,
    val surface: Color,
    val key: Color,
    val hairline: Color,
    val ink: Color,
    val ink2: Color,
    val hero: Color = Color(0xFFFF5B14),
    val stop: Color = Color(0xFFF03A2E),
    val signal: Color = Color(0xFF21854D),
    val listen: Color = Color(0xFF31C66B),
    val socket: Color = Color(0xFF757575),
    val night: Color = Color(0xFF000000),
    val isDark: Boolean = false,
)

private val LightInstrument = InstrumentColors(
    paper = Color(0xFFE4E4E1),
    surface = Color(0xFFEFEFEC),
    key = Color(0xFFF7F7F5),
    hairline = Color(0xFFCBCBC6),
    ink = Color(0xFF111111),
    ink2 = Color(0xFF535351),
    isDark = false,
)

private val DarkInstrument = InstrumentColors(
    paper = Color(0xFF121212),
    surface = Color(0xFF1C1C1C),
    key = Color(0xFF262626),
    hairline = Color(0xFF2E2E2E),
    ink = Color(0xFFF2F2F2),
    ink2 = Color(0xFFB8B8B5),
    isDark = true,
)

val LocalInstrumentColors = staticCompositionLocalOf { LightInstrument }

val MonoLabelStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    letterSpacing = 0.2.sp,
)

@Composable
fun MuseDiveTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val instrument = if (darkTheme) DarkInstrument else LightInstrument
    val materialColors = if (darkTheme) {
        darkColorScheme(
            primary = instrument.hero,
            onPrimary = Color.Black,
            background = instrument.paper,
            onBackground = instrument.ink,
            surface = instrument.surface,
            onSurface = instrument.ink,
            outline = instrument.hairline,
        )
    } else {
        lightColorScheme(
            primary = instrument.hero,
            onPrimary = Color.Black,
            background = instrument.paper,
            onBackground = instrument.ink,
            surface = instrument.surface,
            onSurface = instrument.ink,
            outline = instrument.hairline,
        )
    }

    CompositionLocalProvider(LocalInstrumentColors provides instrument) {
        MaterialTheme(
            colorScheme = materialColors,
            content = content,
        )
    }
}

@Composable
fun InstrumentModule(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalInstrumentColors.current
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.surface)
            .border(BorderStroke(0.5.dp, c.hairline), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
fun InstrumentKey(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color? = null,
    enabled: Boolean = true,
    primaryHeight: Boolean = false,
) {
    val c = LocalInstrumentColors.current
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val shape = RoundedCornerShape(10.dp)
    val bg = fill ?: c.key
    val fg = if (fill != null) Color.Black else c.ink
    val borderColor = if (fill != null) Color.Black.copy(alpha = 0.14f) else c.hairline

    Box(
        modifier = modifier
            .fillMaxWidth()
            .offset(y = if (pressed) 1.dp else 0.dp)
            .shadow(
                elevation = if (pressed || !enabled) 0.dp else 3.dp,
                shape = shape,
                ambientColor = Color.Black.copy(alpha = if (c.isDark) 0.9f else 0.25f),
                spotColor = Color.Black.copy(alpha = if (c.isDark) 0.9f else 0.25f),
            )
            .clip(shape)
            .background(if (enabled) bg else bg.copy(alpha = 0.45f))
            .border(BorderStroke(0.5.dp, borderColor), shape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .heightIn(min = if (primaryHeight) 56.dp else 44.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides if (enabled) fg else fg.copy(alpha = 0.5f)) {
            Text(
                text = text,
                fontSize = if (primaryHeight) 16.sp else 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) fg else fg.copy(alpha = 0.5f),
            )
        }
    }
}

@Composable
fun StatusLed(
    lit: Boolean,
    color: Color = LocalInstrumentColors.current.listen,
    modifier: Modifier = Modifier,
) {
    val c = LocalInstrumentColors.current
    Box(
        modifier = modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(if (lit) color else c.socket)
            .border(
                width = 1.dp,
                color = if (lit) color.copy(alpha = 0.5f) else Color.Black.copy(alpha = 0.55f),
                shape = CircleShape,
            ),
    )
}

@Composable
fun StatusBadge(
    label: String,
    lit: Boolean,
    color: Color = LocalInstrumentColors.current.listen,
) {
    val c = LocalInstrumentColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        StatusLed(lit = lit, color = color)
        Text(
            text = label,
            style = MonoLabelStyle,
            color = c.ink2,
        )
    }
}
