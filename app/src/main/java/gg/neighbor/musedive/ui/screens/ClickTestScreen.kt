package gg.neighbor.musedive.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import gg.neighbor.musedive.R
import gg.neighbor.musedive.session.PilotSession
import gg.neighbor.musedive.ui.theme.InstrumentKey
import gg.neighbor.musedive.ui.theme.InstrumentModule
import gg.neighbor.musedive.ui.theme.LocalInstrumentColors
import gg.neighbor.musedive.ui.theme.MonoLabelStyle
import kotlinx.coroutines.launch

@Composable
fun ClickTestScreen(
    session: PilotSession,
    onBack: () -> Unit,
) {
    val c = LocalInstrumentColors.current
    val density = LocalDensity.current.density
    val scope = rememberCoroutineScope()
    val accessibilitySvc by session.accessibility.collectAsState()

    var hitCount by remember { mutableIntStateOf(0) }
    var targetCenterDp by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var statusText by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.paper)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.click_test_title),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = c.ink,
            )
            InstrumentKey(
                text = stringResource(R.string.action_back),
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(0.32f),
            )
        }

        InstrumentModule {
            Text(
                text = stringResource(R.string.click_test_hint),
                fontSize = 14.sp,
                color = c.ink2,
            )

            // Red/green inspection target per DESIGN.md
            val targetColor = if (hitCount > 0) c.listen else c.stop
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(targetColor)
                    .onGloballyPositioned { coords ->
                        val rect = coords.boundsInRoot()
                        targetCenterDp = (rect.center.x / density).toDouble() to (rect.center.y / density).toDouble()
                    }
                    .clickable {
                        hitCount += 1
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (hitCount > 0) "HIT ($hitCount)" else "TARGET",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.Black,
                )
            }

            if (statusText.isNotEmpty()) {
                Text(text = statusText, style = MonoLabelStyle, color = c.ink2)
            }

            InstrumentKey(
                text = stringResource(R.string.click_test_run),
                fill = c.hero,
                enabled = accessibilitySvc != null && targetCenterDp != null,
                onClick = {
                    val svc = accessibilitySvc ?: return@InstrumentKey
                    val (tx, ty) = targetCenterDp ?: return@InstrumentKey
                    scope.launch {
                        val ok = svc.tap(tx, ty)
                        statusText = if (ok) "dispatched tap at (${tx.toInt()}, ${ty.toInt()})" else "tap failed"
                    }
                },
            )
        }
    }
}
