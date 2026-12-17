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
import gg.neighbor.musedive.ui.theme.StatusLed

@Composable
fun MuseLinkScreen(
    session: PilotSession,
    onBack: () -> Unit,
) {
    val c = LocalInstrumentColors.current
    val museState by session.museState.collectAsState()
    var jsonInput by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    val savedMsg = stringResource(R.string.muse_link_saved)
    val errorMsg = stringResource(R.string.muse_link_error_format)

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
                text = stringResource(R.string.muse_link_title),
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = "status", style = MonoLabelStyle, color = c.ink2)
                    StatusLed(lit = museState.connected, color = c.listen)
                }
                Text(text = museState.status, fontSize = 15.sp, color = c.ink)
                if (museState.nodeId.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.muse_link_node, museState.nodeId),
                        style = MonoLabelStyle,
                        color = c.ink2,
                    )
                }
            }

            InstrumentModule {
                Text(
                    text = "muse-pairing.json",
                    style = MonoLabelStyle,
                    color = c.ink2,
                )
                OutlinedTextField(
                    value = jsonInput,
                    onValueChange = { jsonInput = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.muse_link_hint),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    },
                )
                if (feedback != null) {
                    Text(
                        text = feedback!!,
                        fontSize = 13.sp,
                        color = if (isError) c.stop else c.signal,
                    )
                }
                InstrumentKey(
                    text = stringResource(R.string.action_import_json),
                    fill = c.hero,
                    enabled = jsonInput.isNotBlank(),
                    onClick = {
                        val err = session.muse.importPairingJson(jsonInput)
                        if (err != null) {
                            feedback = errorMsg
                            isError = true
                        } else {
                            feedback = savedMsg
                            isError = false
                            jsonInput = ""
                        }
                    },
                )
                if (museState.paired) {
                    InstrumentKey(
                        text = stringResource(R.string.action_forget_pairing),
                        onClick = {
                            session.muse.forget()
                            feedback = null
                        },
                    )
                }
            }
        }
    }
}
