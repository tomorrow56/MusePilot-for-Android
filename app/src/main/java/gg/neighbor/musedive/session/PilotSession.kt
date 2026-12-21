package gg.neighbor.musedive.session

import android.content.Context
import gg.neighbor.musedive.controller.PhoneController
import gg.neighbor.musedive.device.BlePairingState
import gg.neighbor.musedive.device.MuseBlePairer
import gg.neighbor.musedive.device.MuseBridge
import gg.neighbor.musedive.device.MuseBridgeState
import gg.neighbor.musedive.device.TalkState
import gg.neighbor.musedive.device.VoiceTalkController
import gg.neighbor.musedive.service.MuseDiveAccessibilityService
import gg.neighbor.musedive.service.MuseForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val muse = MuseBridge(context)
    val blePairer = MuseBlePairer(context, muse)
    val talk = VoiceTalkController(context, muse)
    val accessibility: StateFlow<MuseDiveAccessibilityService?> = MuseDiveAccessibilityService.instance

    private val _state = MutableStateFlow(PilotSessionState())
    val state: StateFlow<PilotSessionState> = _state.asStateFlow()

    val museState: StateFlow<MuseBridgeState> = muse.state
    val blePairingState: StateFlow<BlePairingState> = blePairer.state
    val talkState: StateFlow<TalkState> = talk.state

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
        scope.launch {
            combine(_state, museState, talkState, accessibility) { s, m, t, svc ->
                Quad(s, m, t, svc)
            }.collect { (s, m, t, svc) ->
                val overlay = svc?.overlay ?: return@collect
                if (s.phase != SessionPhase.IDLE) {
                    overlay.show { toggleTalk() }
                    overlay.updateState(
                        sessionPhase = s.phase,
                        connected = m.connected,
                        talkState = t,
                        actionLabel = m.lastCommand,
                    )
                } else {
                    overlay.hide()
                }
            }
        }
    }

    fun prepareAndWait() {
        val svc = accessibility.value
        if (svc == null) {
            _state.update {
                it.copy(
                    phase = SessionPhase.IDLE,
                    note = "Enable MusePilot Accessibility Service in Setup first.",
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

    fun toggleTalk() {
        talk.toggle {
            if (_state.value.phase == SessionPhase.IDLE) {
                prepareAndWait()
            }
            _state.value.phase != SessionPhase.IDLE && muse.state.value.paired
        }
    }

    fun stop() {
        talk.cancel()
        muse.disconnect()
        accessibility.value?.overlay?.hide()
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

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}
