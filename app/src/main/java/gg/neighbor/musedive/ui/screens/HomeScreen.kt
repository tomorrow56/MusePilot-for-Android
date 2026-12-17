package gg.neighbor.musedive.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import gg.neighbor.musedive.R
import gg.neighbor.musedive.device.TalkPhase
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
    val context = LocalContext.current
    val sessionState by session.state.collectAsState()
    val museState by session.museState.collectAsState()
    val talkState by session.talkState.collectAsState()
    val accessibilitySvc by session.accessibility.collectAsState()

    val accessibilityReady = accessibilitySvc != null
    val active = sessionState.phase != SessionPhase.IDLE

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            session.toggleTalk()
        }
    }

    fun onTalkPressed() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            session.toggleTalk()
        }
    }

    val phaseLabel = when {
        talkState.phase == TalkPhase.LISTENING -> stringResource(R.string.talk_listening)
        talkState.phase == TalkPhase.SENDING -> stringResource(R.string.talk_sending)
        talkState.phase == TalkPhase.THINKING -> stringResource(R.string.talk_thinking)
        talkState.phase == TalkPhase.SPEAKING -> stringResource(R.string.talk_speaking)
        sessionState.phase == SessionPhase.IDLE -> stringResource(R.string.status_idle)
        sessionState.phase == SessionPhase.WAITING -> stringResource(R.string.status_waiting)
        else -> stringResource(R.string.status_running)
    }

    val displayNote = when {
        talkState.phase == TalkPhase.SPEAKING && talkState.reply.isNotEmpty() -> talkState.reply
        talkState.phase == TalkPhase.ERROR && talkState.status.isNotEmpty() -> talkState.status
        talkState.heard.isNotEmpty() && talkState.phase != TalkPhase.IDLE -> talkState.heard
        sessionState.note.isNotEmpty() -> sessionState.note
        else -> museState.status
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
            // Black display module (tap face to talk)
            val displayShape = RoundedCornerShape(22.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(displayShape)
                    .background(c.night)
                    .border(1.dp, c.hairline.copy(alpha = 0.35f), displayShape)
                    .clickable(enabled = accessibilityReady && museState.paired) { onTalkPressed() }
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
                            lit = active || talkState.phase != TalkPhase.IDLE,
                            color = when {
                                talkState.phase == TalkPhase.LISTENING -> Color(0xFF00D4FF)
                                talkState.phase == TalkPhase.SPEAKING -> Color(0xFFA855F7)
                                talkState.phase == TalkPhase.ERROR -> c.stop
                                sessionState.phase == SessionPhase.RUNNING ||
                                    talkState.phase == TalkPhase.THINKING -> c.hero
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
                        text = displayNote,
                        fontSize = 13.sp,
                        color = if (sessionState.noteIsProblem || talkState.phase == TalkPhase.ERROR) c.stop else Color(0xFFB8B8B5),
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

        // Voice talk button when active & paired
        if (active && museState.paired) {
            InstrumentKey(
                text = when (talkState.phase) {
                    TalkPhase.LISTENING -> stringResource(R.string.action_talk_send)
                    TalkPhase.SENDING, TalkPhase.THINKING, TalkPhase.SPEAKING ->
                        stringResource(R.string.action_talk_cancel)
                    else -> stringResource(R.string.action_talk_muse)
                },
                onClick = { onTalkPressed() },
                fill = if (talkState.phase == TalkPhase.LISTENING) Color(0xFF0099CC) else c.hero,
                primaryHeight = true,
            )
        }

        // Primary Prepare / Stop key pinned outside scroll
        if (active) {
            InstrumentKey(
                text = stringResource(R.string.action_stop),
                onClick = { session.stop() },
                fill = c.stop,
                primaryHeight = false,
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
