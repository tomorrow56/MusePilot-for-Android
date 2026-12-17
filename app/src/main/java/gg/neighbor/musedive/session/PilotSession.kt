package gg.neighbor.musedive.session

import android.content.Context
import gg.neighbor.musedive.controller.PhoneController
import gg.neighbor.musedive.device.BlePairingState
import gg.neighbor.musedive.device.MuseBlePairer
import gg.neighbor.musedive.device.MuseBridge
import gg.neighbor.musedive.device.MuseBridgeState
import gg.neighbor.musedive.service.MuseDiveAccessibilityService
import gg.neighbor.musedive.service.MuseForegroundService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

enum class SessionPhase {
    IDLE,
    WAITING,
    RUNNING,
}

data class PilotSessionState(
    val phase: SessionPhase = SessionPhase.IDLE,
    val note: String = "",
    val noteIsProblem: Boolean = false,
)

class PilotSession(private val context: Context) {
    val muse = MuseBridge(context)
    val blePairer = MuseBlePairer(context, muse)
    val accessibility: StateFlow<MuseDiveAccessibilityService?> = MuseDiveAccessibilityService.instance

    private val _state = MutableStateFlow(PilotSessionState())
    val state: StateFlow<PilotSessionState> = _state.asStateFlow()

    val museState: StateFlow<MuseBridgeState> = muse.state
    val blePairingState: StateFlow<BlePairingState> = blePairer.state

    val controller = PhoneController(
        museBridge = muse,
        isArmed = { _state.value.phase != SessionPhase.IDLE },
        onActivityChange = { busy, note ->
            _state.update { current ->
                if (current.phase == SessionPhase.IDLE) current
                else current.copy(
                    phase = if (busy) SessionPhase.RUNNING else SessionPhase.WAITING,
                    note = note,
                    noteIsProblem = false,
                )
            }
        },
    )

    init {
        muse.onInvoke = { command, params ->
            controller.handle(command, params)
        }
    }

    fun prepareAndWait() {
        val svc = accessibility.value
        if (svc == null) {
            _state.update {
                it.copy(
                    phase = SessionPhase.IDLE,
                    note = "Enable MuseDive Accessibility Service in Setup first.",
                    noteIsProblem = true,
                )
            }
            return
        }
        _state.update {
            it.copy(
                phase = SessionPhase.WAITING,
                note = "",
                noteIsProblem = false,
            )
        }
        MuseForegroundService.start(context)
        if (muse.state.value.paired) {
            muse.connect()
        }
    }

    fun stop() {
        muse.disconnect()
        runCatching { MuseForegroundService.stop(context) }
        _state.update {
            it.copy(
                phase = SessionPhase.IDLE,
                note = "",
                noteIsProblem = false,
            )
        }
    }

    suspend fun runLocalPlan(planText: String): JSONObject = controller.executeLocalPlan(planText)
}
