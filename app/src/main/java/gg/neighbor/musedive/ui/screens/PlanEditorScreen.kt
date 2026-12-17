package gg.neighbor.musedive.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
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

private const val SAMPLE_PLAN = """ADVPILOT 1
OPEN Settings | 設定
TAP Battery | バッテリー
SEE Battery | バッテリー
END"""

@Composable
fun PlanEditorScreen(
    session: PilotSession,
    onBack: () -> Unit,
) {
    val c = LocalInstrumentColors.current
    val scope = rememberCoroutineScope()
    val accessibilitySvc by session.accessibility.collectAsState()

    var planText by remember { mutableStateOf(SAMPLE_PLAN) }
    var running by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf("") }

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
                text = stringResource(R.string.plan_editor_title),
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
                Text(
                    text = stringResource(R.string.plan_editor_hint),
                    fontSize = 13.sp,
                    color = c.ink2,
                )
                OutlinedTextField(
                    value = planText,
                    onValueChange = { planText = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp),
                    textStyle = MonoLabelStyle.copy(fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                )
                InstrumentKey(
                    text = stringResource(R.string.action_run_plan),
                    fill = c.hero,
                    enabled = accessibilitySvc != null && !running,
                    onClick = {
                        running = true
                        resultText = "running…"
                        scope.launch {
                            val res = session.runLocalPlan(planText)
                            val payload = res.optJSONObject("payload")
                            resultText = if (payload != null) {
                                "outcome=${payload.optString("outcome")} reason=${payload.optString("reason", "-")}"
                            } else {
                                res.optString("error", res.toString())
                            }
                            running = false
                        }
                    },
                )
                if (resultText.isNotEmpty()) {
                    Text(text = resultText, style = MonoLabelStyle, color = c.ink)
                }
            }
        }
    }
}
