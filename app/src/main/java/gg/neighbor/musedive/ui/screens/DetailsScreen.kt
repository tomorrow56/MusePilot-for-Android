package gg.neighbor.musedive.ui.screens

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import gg.neighbor.musedive.R
import gg.neighbor.musedive.service.MuseDiveAccessibilityService
import gg.neighbor.musedive.session.PilotSession
import gg.neighbor.musedive.ui.theme.InstrumentKey
import gg.neighbor.musedive.ui.theme.InstrumentModule
import gg.neighbor.musedive.ui.theme.LocalInstrumentColors
import gg.neighbor.musedive.ui.theme.MonoLabelStyle

@Composable
fun DetailsScreen(
    session: PilotSession,
    onOpenClickTest: () -> Unit,
    onOpenPlanEditor: () -> Unit,
    onBack: () -> Unit,
) {
    val c = LocalInstrumentColors.current
    val accessibilitySvc by session.accessibility.collectAsState()
    val museState by session.museState.collectAsState()
    val dims = accessibilitySvc?.screenDimensions()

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
                text = stringResource(R.string.details_title),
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

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            InstrumentModule {
                Text(text = "diagnostics", style = MonoLabelStyle, color = c.ink2)
                DiagRow("android", "API ${Build.VERSION.SDK_INT} (${Build.MODEL})")
                DiagRow("accessibility", if (accessibilitySvc != null) "connected" else "disabled")
                DiagRow("screenshot", if (MuseDiveAccessibilityService.canTakeScreenshots) "supported" else "api < 30")
                DiagRow("screen dp", dims?.let { "${it.widthDp} x ${it.heightDp}" } ?: "-")
                DiagRow("muse", if (museState.connected) "connected" else if (museState.paired) "paired" else "unpaired")
                DiagRow("last cmd", museState.lastCommand.ifEmpty { "-" })
            }

            InstrumentModule {
                Text(text = "tools", style = MonoLabelStyle, color = c.ink2)
                InstrumentKey(
                    text = stringResource(R.string.action_click_test),
                    onClick = onOpenClickTest,
                )
                InstrumentKey(
                    text = stringResource(R.string.action_plan_editor),
                    onClick = onOpenPlanEditor,
                )
            }
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    val c = LocalInstrumentColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MonoLabelStyle, color = c.ink2)
        Text(text = value, style = MonoLabelStyle, color = c.ink)
    }
}
