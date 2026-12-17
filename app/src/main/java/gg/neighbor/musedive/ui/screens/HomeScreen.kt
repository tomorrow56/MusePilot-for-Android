package gg.neighbor.musedive.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import gg.neighbor.musedive.R
import gg.neighbor.musedive.session.PilotSession
import gg.neighbor.musedive.session.SessionPhase
import gg.neighbor.musedive.ui.components.MuseFaceCanvas
import gg.neighbor.musedive.ui.theme.InstrumentKey
import gg.neighbor.musedive.ui.theme.InstrumentModule
import gg.neighbor.musedive.ui.theme.LocalInstrumentColors
import gg.neighbor.musedive.ui.theme.MonoLabelStyle
import gg.neighbor.musedive.ui.theme.StatusBadge
import gg.neighbor.musedive.ui.theme.StatusLed

@Composable
fun HomeScreen(
    session: PilotSession,
    onOpenSetup: () -> Unit,
    onOpenMuseLink: () -> Unit,
    onOpenDetails: () -> Unit,
) {
    val c = LocalInstrumentColors.current
    val sessionState by session.state.collectAsState()
    val museState by session.museState.collectAsState()
    val accessibilitySvc by session.accessibility.collectAsState()

    val accessibilityReady = accessibilitySvc != null
    val active = sessionState.phase != SessionPhase.IDLE

    val phaseLabel = when (sessionState.phase) {
        SessionPhase.IDLE -> stringResource(R.string.status_idle)
        SessionPhase.WAITING -> stringResource(R.string.status_waiting)
        SessionPhase.RUNNING -> stringResource(R.string.status_running)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.paper)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "musedive · android",
                style = MonoLabelStyle,
                color = c.ink2,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatusBadge(label = "a11y", lit = accessibilityReady)
                StatusBadge(label = "muse", lit = museState.connected)
            }
        }

        // Scrollable body
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Black display module
            val displayShape = RoundedCornerShape(22.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(displayShape)
                    .background(c.night)
                    .border(1.dp, c.hairline.copy(alpha = 0.35f), displayShape)
                    .padding(20.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StatusLed(
                            lit = active,
                            color = when {
                                sessionState.phase == SessionPhase.RUNNING -> c.hero
                                museState.connected -> c.listen
                                active -> Color(0xFFFFC107)
                                else -> c.socket
                            },
                        )
                        Text(
                            text = if (museState.lastCommand.isNotEmpty()) museState.lastCommand else "ready",
                            style = MonoLabelStyle,
                            color = Color(0xFFB8B8B5),
                        )
                    }

                    MuseFaceCanvas(
                        phase = sessionState.phase,
                        connected = museState.connected,
                        size = 96.dp,
                    )

                    Text(
                        text = phaseLabel,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )

                    Text(
                        text = sessionState.note.ifEmpty { museState.status },
                        fontSize = 13.sp,
                        color = if (sessionState.noteIsProblem) c.stop else Color(0xFFB8B8B5),
                    )
                }
            }

            if (!accessibilityReady && !active) {
                InstrumentModule {
                    Text(
                        text = stringResource(R.string.hint_setup_needed),
                        fontSize = 14.sp,
                        color = c.ink2,
                    )
                }
            }

            // Secondary navigation keys
            InstrumentModule {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    InstrumentKey(
                        text = stringResource(R.string.action_setup),
                        onClick = onOpenSetup,
                        modifier = Modifier.weight(1f),
                    )
                    InstrumentKey(
                        text = stringResource(R.string.action_muse_link),
                        onClick = onOpenMuseLink,
                        modifier = Modifier.weight(1f),
                    )
                }
                InstrumentKey(
                    text = stringResource(R.string.action_details),
                    onClick = onOpenDetails,
                )
            }
        }

        // Primary Prepare / Stop key pinned outside scroll
        if (active) {
            InstrumentKey(
                text = stringResource(R.string.action_stop),
                onClick = { session.stop() },
                fill = c.stop,
                primaryHeight = true,
            )
        } else {
            InstrumentKey(
                text = stringResource(R.string.action_prepare_wait),
                onClick = { session.prepareAndWait() },
                fill = c.hero,
                enabled = accessibilityReady,
                primaryHeight = true,
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
    }
}
