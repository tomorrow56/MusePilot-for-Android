package gg.neighbor.musedive.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import gg.neighbor.musedive.R
import gg.neighbor.musedive.device.BlePairingPhase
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
    val bleState by session.blePairingState.collectAsState()

    var sdkTokenInput by remember { mutableStateOf("") }
    var bleError by remember { mutableStateOf<String?>(null) }

    var jsonInput by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    val savedMsg = stringResource(R.string.muse_link_saved)
    val errorMsg = stringResource(R.string.muse_link_error_format)
    val permDeniedMsg = stringResource(R.string.muse_link_ble_perm_denied)

    val blePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            bleError = session.blePairer.start(sdkTokenInput)
        } else {
            bleError = permDeniedMsg
        }
    }

    val bleActive = bleState.phase == BlePairingPhase.ADVERTISING ||
        bleState.phase == BlePairingPhase.CONNECTED ||
        bleState.phase == BlePairingPhase.CONFIRMED ||
        bleState.phase == BlePairingPhase.VERIFYING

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
                    StatusLed(lit = museState.connected || museState.paired, color = c.listen)
                }
                Text(text = museState.status, fontSize = 15.sp, color = c.ink)
                if (museState.nodeId.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.muse_link_node, museState.nodeId),
                        style = MonoLabelStyle,
                        color = c.ink2,
                    )
                }
                if (museState.paired) {
                    InstrumentKey(
                        text = stringResource(R.string.action_forget_pairing),
                        onClick = {
                            session.blePairer.stop()
                            session.muse.forget()
                            feedback = null
                            bleError = null
                        },
                    )
                }
            }

            // Primary: On-device BLE Pairing (Community Pairing v5)
            InstrumentModule {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.muse_link_ble_title),
                        style = MonoLabelStyle,
                        color = c.ink2,
                    )
                    StatusLed(
                        lit = bleActive || bleState.phase == BlePairingPhase.PAIRED,
                        color = if (bleState.phase == BlePairingPhase.PAIRED) c.listen else c.hero,
                    )
                }
                Text(
                    text = stringResource(R.string.muse_link_ble_desc),
                    fontSize = 13.sp,
                    color = c.ink2,
                )
                OutlinedTextField(
                    value = sdkTokenInput,
                    onValueChange = {
                        sdkTokenInput = it
                        bleError = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !bleActive,
                    visualTransformation = PasswordVisualTransformation(),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.muse_link_token_hint),
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    },
                )
                if (bleState.status.isNotEmpty()) {
                    Text(
                        text = bleState.status,
                        fontSize = 13.sp,
                        color = when (bleState.phase) {
                            BlePairingPhase.ERROR -> c.stop
                            BlePairingPhase.PAIRED -> c.signal
                            else -> c.ink
                        },
                    )
                }
                if (bleError != null) {
                    Text(
                        text = bleError!!,
                        fontSize = 13.sp,
                        color = c.stop,
                    )
                }
                if (bleActive) {
                    InstrumentKey(
                        text = stringResource(R.string.action_stop_ble_pairing),
                        fill = c.stop,
                        onClick = {
                            session.blePairer.stop()
                            bleError = null
                        },
                    )
                } else {
                    InstrumentKey(
                        text = stringResource(R.string.action_start_ble_pairing),
                        fill = c.hero,
                        enabled = sdkTokenInput.isNotBlank(),
                        onClick = {
                            bleError = null
                            if (session.blePairer.hasRequiredPermissions()) {
                                bleError = session.blePairer.start(sdkTokenInput)
                            } else {
                                blePermissionLauncher.launch(session.blePairer.requiredPermissions())
                            }
                        },
                    )
                }
            }

            // Secondary / Fallback: Manual muse-pairing.json import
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
                        .heightIn(min = 120.dp),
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
            }
        }
    }
}
