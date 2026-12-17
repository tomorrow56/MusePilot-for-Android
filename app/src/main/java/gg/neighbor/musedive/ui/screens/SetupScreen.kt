package gg.neighbor.musedive.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import gg.neighbor.musedive.R
import gg.neighbor.musedive.session.PilotSession
import gg.neighbor.musedive.ui.theme.InstrumentKey
import gg.neighbor.musedive.ui.theme.InstrumentModule
import gg.neighbor.musedive.ui.theme.LocalInstrumentColors
import gg.neighbor.musedive.ui.theme.MonoLabelStyle
import gg.neighbor.musedive.ui.theme.StatusLed

@Composable
fun SetupScreen(
    session: PilotSession,
    onOpenMuseLink: () -> Unit,
    onBack: () -> Unit,
) {
    val c = LocalInstrumentColors.current
    val context = LocalContext.current
    val accessibilitySvc by session.accessibility.collectAsState()
    val museState by session.museState.collectAsState()

    var notificationsGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsGranted = granted
    }

    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        micGranted = granted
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.setup_title),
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
            SetupStepCard(
                number = "01",
                title = stringResource(R.string.setup_step_accessibility),
                description = stringResource(R.string.setup_step_accessibility_desc),
                done = accessibilitySvc != null,
                actionLabel = stringResource(R.string.action_open_accessibility),
                onAction = {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                },
            )

            SetupStepCard(
                number = "02",
                title = stringResource(R.string.setup_step_notifications),
                description = stringResource(R.string.setup_step_notifications_desc),
                done = notificationsGranted,
                actionLabel = stringResource(R.string.action_request_notifications),
                onAction = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        notificationsGranted = true
                    }
                },
            )

            SetupStepCard(
                number = "03",
                title = stringResource(R.string.setup_step_muse),
                description = stringResource(R.string.setup_step_muse_desc),
                done = museState.paired,
                actionLabel = stringResource(R.string.action_muse_link),
                onAction = onOpenMuseLink,
            )

            SetupStepCard(
                number = "04",
                title = stringResource(R.string.setup_step_mic),
                description = stringResource(R.string.setup_step_mic_desc),
                done = micGranted,
                actionLabel = stringResource(R.string.action_request_mic),
                onAction = {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
            )
        }
    }
}

@Composable
private fun SetupStepCard(
    number: String,
    title: String,
    description: String,
    done: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val c = LocalInstrumentColors.current
    InstrumentModule {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = number, style = MonoLabelStyle, color = c.ink2)
            StatusLed(lit = done, color = c.listen)
        }
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            color = c.ink,
        )
        Text(
            text = description,
            fontSize = 13.sp,
            color = c.ink2,
        )
        InstrumentKey(
            text = actionLabel,
            onClick = onAction,
        )
    }
}
