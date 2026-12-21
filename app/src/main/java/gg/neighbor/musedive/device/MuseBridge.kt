// Portions translated from the Muse Gadget SDK (linux/src/musegadget/muse_api.py and link_client.py)
// and MuseDive for iPhone. Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.device

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import gg.neighbor.musedive.core.MuseControlDecoder
import gg.neighbor.musedive.core.MuseControlFraming
import gg.neighbor.musedive.core.MuseHeader
import gg.neighbor.musedive.core.MuseNoiseXXInitiator
import gg.neighbor.musedive.core.MuseNoiseTransport
import gg.neighbor.musedive.core.MusePairingRecord
import gg.neighbor.musedive.core.MuseServerHosts
import gg.neighbor.musedive.core.MuseServiceFrame
import gg.neighbor.musedive.core.MuseServiceType
import gg.neighbor.musedive.core.MuseTurn
import gg.neighbor.musedive.core.MuseTurnEvent
import gg.neighbor.musedive.core.MuseTurnException
import gg.neighbor.musedive.core.MuseTurnReader
import gg.neighbor.musedive.core.MuseReplayScope
import gg.neighbor.musedive.core.MuseVM
import gg.neighbor.musedive.core.MuseVMSelector
import gg.neighbor.musedive.core.MuseVoiceNote
import gg.neighbor.musedive.core.MuseVoiceOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class MuseBridgeState(
    val paired: Boolean = false,
    val connected: Boolean = false,
    val status: String = "Not paired",
    val nodeId: String = "",
    val lastCommand: String = "",
)

class MuseBridge(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(MuseBridgeState())
    val state: StateFlow<MuseBridgeState> = _state.asStateFlow()

    var onInvoke: (suspend (command: String, params: JSONObject) -> JSONObject)? = null

    @Volatile
    private var record: MusePairingRecord? = null
    private var runJob: Job? = null

    @Volatile
    var activeSession: ActiveNoiseSession? = null
        private set

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val prefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (_: Exception) {
            context.getSharedPreferences(PREFS_NAME + "_fallback", Context.MODE_PRIVATE)
        }
    }

    init {
        loadSavedPairing()
        importStagedPairingIfPresent()
    }

    fun importPairingJson(jsonText: String): String? {
        val parsed = MusePairingRecord.fromJsonString(jsonText)
            ?: return "The pairing JSON is not in the right format"
        savePairingRecord(parsed)
        return null
    }

    fun savePairingRecord(parsed: MusePairingRecord) {
        savePairing(parsed)
        record = parsed
        _state.update {
            it.copy(
                paired = true,
                nodeId = parsed.nodeId,
                status = "Paired (not connected)",
            )
        }
    }

    fun forget() {
        disconnect()
        prefs.edit().remove(KEY_PAIRING).apply()
        record = null
        _state.value = MuseBridgeState(
            paired = false,
            connected = false,
            status = "Not paired",
            nodeId = "",
            lastCommand = "",
        )
    }

    private fun loadSavedPairing() {
        val raw = prefs.getString(KEY_PAIRING, null) ?: return
        val parsed = MusePairingRecord.fromJsonString(raw) ?: return
        record = parsed
        _state.update {
            it.copy(
                paired = true,
                nodeId = parsed.nodeId,
                status = "Paired (not connected)",
            )
        }
    }

    private fun savePairing(value: MusePairingRecord) {
        prefs.edit().putString(KEY_PAIRING, value.toJson().toString()).apply()
    }

    /**
     * Imports a pairing file staged into `cacheDir/muse-pairing.json` (e.g. via adb push)
     * into EncryptedSharedPreferences and deletes the plaintext file immediately.
     */
    private fun importStagedPairingIfPresent() {
        val staged = File(context.cacheDir, "muse-pairing.json")
        if (!staged.exists()) return
        try {
            val text = staged.readText(Charsets.UTF_8)
            importPairingJson(text)
        } catch (_: Exception) {
            // Ignore unreadable staged file
        } finally {
            staged.delete()
        }
    }

    fun connect() {
        if (record == null || runJob?.isActive == true) return
        runJob = scope.launch { connectionLoop() }
    }

    fun disconnect() {
        runJob?.cancel()
        runJob = null
        activeSession?.close()
        activeSession = null
        _state.update {
            it.copy(
                connected = false,
                status = if (record != null) "Paired (not connected)" else "Not paired",
            )
        }
    }

    suspend fun voiceTurn(
        pcm16k: ShortArray,
        onHeard: (String) -> Unit,
        onReply: (String) -> Unit,
    ): MuseVoiceOutcome {
        val sess = activeSession
        val nodeId = record?.nodeId.orEmpty()
        if (sess == null || !_state.value.connected || nodeId.isEmpty()) {
            return MuseVoiceOutcome.Failed("Not connected to Muse")
        }
        val sessionId = sideChatSessionId(nodeId)
        val body = MuseVoiceNote.body(nodeId, pcm16k, sessionId)
        return sess.voiceTurn(body, sessionId, onHeard, onReply)
    }

    /**
     * The stable side chat for this gadget's voice turns, in UUID format, derived from the
     * node id so the same pairing always lands in the same Muse thread (created by Muse on
     * first use) instead of the main chat.
     */
    private fun sideChatSessionId(nodeId: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("musedive-side-chat:$nodeId".toByteArray(Charsets.UTF_8))
        val bytes = digest.copyOf(16)
        bytes[6] = (bytes[6].toInt() and 0x0F or 0x40).toByte()
        bytes[8] = (bytes[8].toInt() and 0x3F or 0x80).toByte()
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    suspend fun uploadFile(
        path: String,
        data: ByteArray,
        filename: String = "screen.jpg",
        mimeType: String = "image/jpeg",
    ): Boolean {
        val session = activeSession ?: return false
        return session.uploadFile(path, data, filename, mimeType)
    }

    private suspend fun connectionLoop() {
        var backoffMs = 2_000L
        while (scope.isActive) {
            var current = record ?: run {
                _state.update { it.copy(connected = false, status = "Not paired") }
                return
            }
            _state.update { it.copy(status = "Checking the Muse VM…") }
            val (vms, httpStatus) = fetchVMs(current)
            if (!scope.isActive) break

            if (httpStatus == 401) {
                _state.update { it.copy(status = "Renewing the token…") }
                val refreshed = refreshToken(current)
                if (refreshed != null) {
                    current = current.copy(
                        accessToken = refreshed.first,
                        refreshToken = refreshed.second,
                    )
                    record = current
                    savePairing(current)
                    continue
                } else {
                    _state.update {
                        it.copy(connected = false, status = "The token has expired. Pair again.")
                    }
                    break
                }
            }

            val selected = MuseVMSelector.select(vms, current.preferredVmId)
            if (selected == null) {
                _state.update {
                    it.copy(connected = false, status = "Cannot connect to the Muse VM (retrying soon)")
                }
                delay(backoffMs)
                backoffMs = minOf(backoffMs * 2, 20_000L)
                continue
            }

            val (vm, sessionId) = selected
            _state.update { it.copy(status = "Connecting to Muse ($sessionId)…") }
            val session = ActiveNoiseSession(
                client = http,
                noiseHost = MuseServerHosts.noiseHost(current.noiseHost),
                vmId = sessionId,
                vmAuthToken = vm.vmAuthToken,
                nodeId = current.nodeId,
                commands = registeredCommands(),
                guide = DEVICE_GUIDE,
                onRegistered = {
                    backoffMs = 2_000L
                    _state.update {
                        it.copy(connected = true, status = "Connected to Muse (waiting for instructions)")
                    }
                },
                onInvoke = { command, params ->
                    _state.update { it.copy(lastCommand = command) }
                    val handler = onInvoke
                    if (handler != null) {
                        handler(command, params)
                    } else {
                        JSONObject().put("ok", false).put("error", "no command handler installed")
                    }
                },
            )
            activeSession = session
            val outcome = session.run()
            activeSession = null
            _state.update { it.copy(connected = false) }
            if (!scope.isActive) break

            when (outcome) {
                is ActiveNoiseSession.Outcome.Unpaired -> {
                    forget()
                    _state.update { it.copy(status = "Muse removed this device") }
                    return
                }
                is ActiveNoiseSession.Outcome.AuthRejected -> {
                    backoffMs = 2_000L
                    _state.update { it.copy(status = "Signing in again…") }
                }
                is ActiveNoiseSession.Outcome.Forbidden -> {
                    _state.update { it.copy(status = "Muse refused (retrying soon)") }
                    delay(backoffMs)
                    backoffMs = minOf(backoffMs * 2, 20_000L)
                }
                is ActiveNoiseSession.Outcome.Closed -> {
                    _state.update { it.copy(status = "Disconnected (${outcome.reason}), reconnecting…") }
                    delay(backoffMs)
                    backoffMs = minOf(backoffMs * 2, 20_000L)
                }
            }
        }
    }

    private suspend fun fetchVMs(rec: MusePairingRecord): Pair<List<MuseVM>, Int?> =
        withContext(Dispatchers.IO) {
            val root = MuseServerHosts.apiRoot(rec.apiUrlV2)
            val req = Request.Builder()
                .url("$root/fetch_vms")
                .get()
                .header("Authorization", "Bearer ${rec.accessToken}")
                .header("X-API-Version", "1.0.0")
                .header("User-Agent", USER_AGENT)
                .build()
            try {
                http.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val bodyStr = resp.body?.string().orEmpty()
                    if (code != 200) return@withContext emptyList<MuseVM>() to code
                    val json = JSONObject(bodyStr)
                    val list = json.optJSONArray("vm_list") ?: return@withContext emptyList<MuseVM>() to code
                    val vms = mutableListOf<MuseVM>()
                    for (i in 0 until list.length()) {
                        val entry = list.optJSONObject(i) ?: continue
                        val vmUrl = entry.optString("vm_ws_url", "").ifEmpty { entry.optString("vm_url", "") }
                        val token = entry.optString("vm_auth_token", "")
                        if (vmUrl.isEmpty() || token.isEmpty()) continue
                        vms.add(
                            MuseVM(
                                vmId = entry.optString("vm_id", ""),
                                vmName = entry.optString("vm_name", ""),
                                vmUrl = vmUrl,
                                vmAuthToken = token,
                                isDefault = entry.optBoolean("default", false),
                            )
                        )
                    }
                    vms to code
                }
            } catch (_: Exception) {
                emptyList<MuseVM>() to null
            }
        }

    private suspend fun refreshToken(rec: MusePairingRecord): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val root = MuseServerHosts.apiRoot(rec.apiUrlV2)
            val rawRefresh = rec.refreshToken.substringAfterLast(':')
            val bodyJson = JSONObject().put("device_id", rec.nodeId)
            if (!rec.sdkToken.isNullOrEmpty()) bodyJson.put("sdk_token", rec.sdkToken)
            val req = Request.Builder()
                .url("$root/device_token/refresh")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .header("Authorization", "Bearer hatch_refresh:$rawRefresh")
                .header("User-Agent", USER_AGENT)
                .build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (resp.code != 200) return@withContext null
                    var obj = JSONObject(resp.body?.string().orEmpty())
                    obj.optJSONObject("payload")?.let { obj = it }
                    val access = obj.optString("access_token", "")
                    val refresh = obj.optString("refresh_token", "")
                    if (access.isEmpty() || refresh.isEmpty()) null else access to refresh
                }
            } catch (_: Exception) {
                null
            }
        }

    companion object {
        private const val PREFS_NAME = "gg.neighbor.musedive.muse_v1"
        private const val KEY_PAIRING = "pairing_json"
        const val VERSION = "0.2.0"
        const val USER_AGENT = "musepilot-android/$VERSION"
        const val DISPLAY_NAME = "MusePilot Android"

        fun registeredCommands(): JSONObject {
            val result = " Waits for the screen to settle. Returns UI texts with coordinates, settled and screen_changed."
            fun param(type: String, desc: String) = JSONObject().put("type", type).put("description", desc)
            fun cmd(desc: String, req: JSONObject = JSONObject(), opt: JSONObject = JSONObject(), timeoutMs: Int) =
                JSONObject()
                    .put("description", desc)
                    .put("required", req)
                    .put("optional", opt)
                    .put("timeout_ms", timeoutMs)

            return JSONObject()
                .put(
                    "camera.capture",
                    cmd(
                        desc = "Get a JPEG of the screen for icons or images.",
                        opt = JSONObject().put("quality", param("number", "JPEG quality 0.3-0.85 (default 0.65).")),
                        timeoutMs = 30_000,
                    )
                )
                .put(
                    "phone.screen",
                    cmd(
                        desc = "Read logical dp dimensions and on-screen texts from Android Accessibility tree: x, y is each element's centre to tap, w, h its size. Use include_image=false, upload=false for fast text reads.",
                        opt = JSONObject()
                            .put("include_image", param("boolean", "Include jpeg-base64 in payload (default true)."))
                            .put("upload", param("boolean", "Also upload JPEG to gadget-data/android-screen.jpg (default true).")),
                        timeoutMs = 30_000,
                    )
                )
                .put(
                    "phone.tap",
                    cmd(
                        desc = "Tap a logical dp point (x, y) or an exact or partial visible text label.$result",
                        opt = JSONObject()
                            .put("x", param("number", "Horizontal coordinate in logical dp (0..width)."))
                            .put("y", param("number", "Vertical coordinate in logical dp (0..height)."))
                            .put("label", param("string", "Visible text or contentDescription to locate and tap instead of x,y."))
                            .put("index", param("integer", "0-based match index when multiple labels match (default 0)."))
                            .put("double", param("boolean", "Double-tap instead of single tap (default false)."))
                            .put("long_press_ms", param("integer", "Long-press duration in ms (100..2000)."))
                            .put("wait_s", param("number", "Fixed delay in seconds (0.1-5); omit to settle automatically.")),
                        timeoutMs = 45_000,
                    )
                )
                .put(
                    "phone.type",
                    cmd(
                        desc = "Type UTF-8 text (Japanese, Kanji, English, spaces, emoji, newlines) into the focused field or tap x,y / label first. Uses Android Accessibility ACTION_SET_TEXT with clipboard paste fallback.",
                        req = JSONObject().put("text", param("string", "Exact UTF-8 text to enter.")),
                        opt = JSONObject()
                            .put("x", param("number", "Field x in logical dp, paired with y."))
                            .put("y", param("number", "Field y in logical dp, paired with x."))
                            .put("label", param("string", "Tap this label before typing."))
                            .put("index", param("integer", "Zero-based label match (default 0)."))
                            .put("enter", param("boolean", "Submit / press IME Enter after typing (default false)."))
                            .put("clear", param("boolean", "Replace existing text before entering (default false).")),
                        timeoutMs = 60_000,
                    )
                )
                .put(
                    "phone.key",
                    cmd(
                        desc = "Perform a navigation or editing key action (home, back, recents, notifications, enter, backspace).$result",
                        req = JSONObject().put("key", param("string", "Key name (enter, backspace, home, back, recents, notifications).")),
                        timeoutMs = 15_000,
                    )
                )
                .put(
                    "phone.swipe",
                    cmd(
                        desc = "Swipe by direction (down, up, left, right) or from (from_x, from_y) to (to_x, to_y).$result",
                        opt = JSONObject()
                            .put("direction", param("string", "Scroll/swipe direction: down, up, left, right."))
                            .put("from_x", param("number", "Start x in logical dp."))
                            .put("from_y", param("number", "Start y in logical dp."))
                            .put("to_x", param("number", "End x in logical dp."))
                            .put("to_y", param("number", "End y in logical dp."))
                            .put("duration_ms", param("integer", "Gesture duration in ms (100..2000, default 320).")),
                        timeoutMs = 30_000,
                    )
                )
                .put(
                    "phone.open",
                    cmd(
                        desc = "Open an installed Android app by display name or package name.$result",
                        req = JSONObject().put("name", param("string", "App name (e.g. Settings, 設定, Chrome) or package name.")),
                        timeoutMs = 45_000,
                    )
                )
                .put(
                    "phone.home",
                    cmd(desc = "Return to the Android Home Screen.$result", timeoutMs = 30_000)
                )
                .put(
                    "phone.back",
                    cmd(desc = "Trigger the Android Back navigation action.$result", timeoutMs = 20_000)
                )
                .put(
                    "phone.run",
                    cmd(
                        desc = "Execute an ADVPILOT 1 plan (up to 16 steps: HOME, OPEN, TAP, SEE, BACK, SCROLL UP/DOWN, WAIT, TYPE, ENTER, END). Returns final texts and outcome.",
                        req = JSONObject().put("plan", param("string", "ADVPILOT 1 plan text.")),
                        timeoutMs = 120_000,
                    )
                )
                .put(
                    "device.health",
                    cmd(desc = "Report MusePilot Android status: AccessibilityService, screenshot capability, Muse connection, and logical screen dimensions.", timeoutMs = 15_000)
                )
                .put(
                    "device.guide",
                    cmd(desc = "Return the Markdown guide explaining how to see and operate any app on this Android phone.", timeoutMs = 15_000)
                )
        }

        val DEVICE_GUIDE = """
            # MusePilot Android Controller

            This gadget is MusePilot for Android running natively on the user's Android device. It uses Android's AccessibilityService to read live UI elements and bounds, capture screenshots (Android 11+), dispatch pixel-accurate taps and swipes, enter Japanese/English/emoji text, and launch installed apps directly without any external hardware.

            ## How to operate any app (Observe -> Act -> Verify)

            1. **Observe:** `phone.tap`, `phone.key`, `phone.swipe`, `phone.back`, `phone.open`, and `phone.home` return on-screen `texts` (label, x, y, w, h, clickable) after waiting for the screen to settle. For a fast text read use `phone.screen` with `include_image=false, upload=false`.
            2. **Open an app:** Call `phone.open` with the app's name (English, Japanese, or package name).
            3. **Tap anything:** Tap by `label` or logical dp `(x, y)` coordinates. Use `phone.screen` / `camera.capture` when you need to inspect icons without text.
            4. **Type Japanese, English, or emoji:** Call `phone.type` with `text` and optional `x, y` or `label` to focus first. Add `enter=true` to submit.
            5. **Verify:** Inspect the returned `texts` or run a `phone.run` `ADVPILOT 1` plan with `SEE` verification steps.

            ## Notes
            - Coordinates are logical dp with origin `(0, 0)` at top-left.
            - Commands require the MusePilot Accessibility Service to be enabled and MusePilot to be waiting. Call `device.health` if an action reports not ready.
        """.trimIndent()
    }
}

class ActiveNoiseSession(
    private val client: OkHttpClient,
    private val noiseHost: String,
    private val vmId: String,
    private val vmAuthToken: String,
    private val nodeId: String,
    private val commands: JSONObject,
    private val guide: String,
    private val onRegistered: () -> Unit,
    private val onInvoke: suspend (String, JSONObject) -> JSONObject,
) {
    sealed class Outcome {
        data class Closed(val reason: String) : Outcome()
        data object AuthRejected : Outcome()
        data object Forbidden : Outcome()
        data object Unpaired : Outcome()
    }

    private companion object {
        // Hard cap for one voice turn; the turn normally ends earlier on
        // task.status terminal or reply quiet.
        const val TURN_LIMIT_MS = 120_000L
    }

    private val inbound = Channel<ByteArray>(Channel.UNLIMITED)
    private val openSignal = CompletableDeferred<Int>()
    private var failureReason: String? = null
    private var webSocket: WebSocket? = null
    private var transport: MuseNoiseTransport? = null
    private var controlStreamId: Long = 0L
    private var registerId: String = ""
    private val controlDecoder = MuseControlDecoder()

    private val httpWaiters = ConcurrentHashMap<Long, CompletableDeferred<Pair<Int, ByteArray>>>()
    private val httpBuffers = ConcurrentHashMap<Long, Pair<Int, ByteArrayOutputStream>>()
    private val streamHandlers = ConcurrentHashMap<Long, (MuseServiceFrame) -> Unit>()
    private val invokeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Retired chat IDs of earlier voice turns on this connection: replays of them on a
    // side-chat subscription never reach the next turn (replaces the old mute window).
    private val replayScope = MuseReplayScope()

    fun close() {
        webSocket?.close(1000, "client closing")
        webSocket = null
        inbound.close()
        for ((_, waiter) in httpWaiters) {
            waiter.complete(0 to ByteArray(0))
        }
        httpWaiters.clear()
        httpBuffers.clear()
        streamHandlers.clear()
    }

    suspend fun run(): Outcome {
        try {
            val url = "wss://$noiseHost/v1/noise?vm_id=$vmId"
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $vmAuthToken")
                .header("User-Agent", MuseBridge.USER_AGENT)
                .build()

            webSocket = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    openSignal.complete(response.code)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    inbound.trySend(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    failureReason = "ws closing $code $reason"
                    inbound.close()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    failureReason = "ws closed $code $reason"
                    inbound.close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    failureReason = "${code?.let { "HTTP $it " } ?: ""}${t.message ?: "ws failure"}"
                    if (!openSignal.isCompleted) {
                        openSignal.complete(code ?: -1)
                    }
                    inbound.close()
                }
            })

            val openCode = withTimeoutOrNull(20_000L) { openSignal.await() } ?: -1
            if (openCode == 401) return Outcome.AuthRejected
            if (openCode == 403) return Outcome.Forbidden
            if (openCode !in 100..299) {
                return Outcome.Closed("handshake: ${failureReason ?: "HTTP $openCode"}")
            }

            // Noise XX handshake
            val initiator = MuseNoiseXXInitiator()
            try {
                initiator.initialize()
                val msg1 = initiator.writeMessage1()
                sendBinary(msg1)
                val msg2 = withTimeoutOrNull(15_000L) { inbound.receiveCatching().getOrNull() }
                    ?: return Outcome.Closed("handshake: timeout waiting for msg2")
                initiator.readMessage2(msg2)
                val msg3 = initiator.writeMessage3()
                sendBinary(msg3)
                val (sendState, recvState) = initiator.split()
                transport = MuseNoiseTransport(sendState, recvState)
            } catch (e: Exception) {
                return Outcome.Closed("handshake: ${e.message}")
            }

            // Open /api/gadget/control stream and send link.register
            try {
                val t = transport ?: return Outcome.Closed("no transport")
                val (sid, frames) = t.startStreamRequest("POST", "/api/gadget/control", MuseServiceType.GADGET)
                controlStreamId = sid
                for (f in frames) sendBinary(f)

                registerId = UUID.randomUUID().toString().lowercase()
                val registerMsg = JSONObject()
                    .put("type", "req")
                    .put("id", registerId)
                    .put("method", "link.register")
                    .put(
                        "params",
                        JSONObject()
                            .put("node_id", nodeId)
                            .put("display_name", MuseBridge.DISPLAY_NAME)
                            .put("platform", "android")
                            .put("version", MuseBridge.VERSION)
                            .put("device_family", "gadget")
                            .put("model_id", "musepilot-android")
                            .put("metadata", JSONObject().put("model_name", android.os.Build.MODEL ?: "Android"))
                            .put("is_wakeup_supported", false)
                            .put("commands_v2", commands)
                    )
                sendControl(registerMsg)
            } catch (e: Exception) {
                return Outcome.Closed("register: ${e.message}")
            }

            // Read loop
            for (raw in inbound) {
                val t = transport ?: return Outcome.Closed("no transport")
                val frame = try {
                    t.decryptFrame(raw)
                } catch (e: Exception) {
                    return Outcome.Closed("decrypt: ${e.message}")
                } ?: continue

                if (frame.streamId != controlStreamId) {
                    handleAuxiliaryFrame(frame)
                    continue
                }

                when (val payload = frame.payload) {
                    is MuseServiceFrame.Payload.Reset ->
                        return Outcome.Closed("stream reset: ${payload.reset.reason}")
                    is MuseServiceFrame.Payload.Response -> {
                        if (payload.resp.status !in 200..299) {
                            return if (payload.resp.status == 403) Outcome.Forbidden
                            else Outcome.Closed("control HTTP ${payload.resp.status}")
                        }
                        processControlBytes(payload.resp.body)?.let { return it }
                        if (payload.resp.endBody) return Outcome.Closed("control ended")
                    }
                    is MuseServiceFrame.Payload.BodyChunk -> {
                        processControlBytes(payload.chunk.data)?.let { return it }
                        if (payload.chunk.endBody) return Outcome.Closed("control ended")
                    }
                    else -> {}
                }
            }
            return Outcome.Closed(failureReason ?: "stream closed")
        } finally {
            close()
        }
    }

    suspend fun uploadFile(path: String, data: ByteArray, filename: String, mimeType: String): Boolean {
        val t = transport ?: return false
        val boundary = "musedive-${UUID.randomUUID().toString().replace("-", "")}"
        val body = ByteArrayOutputStream()
        fun addField(name: String, value: String) {
            body.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray(Charsets.UTF_8))
        }
        addField("path", path)
        addField("overwrite", "true")
        addField("create_parent", "true")
        body.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\nContent-Type: $mimeType\r\n\r\n".toByteArray(Charsets.UTF_8))
        body.write(data)
        body.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))

        val headers = listOf(MuseHeader("content-type", "multipart/form-data; boundary=$boundary"))
        return try {
            val (sid, frames) = t.encryptHttpRequest(
                method = "POST",
                path = "/fs/upload",
                body = body.toByteArray(),
                service = MuseServiceType.DAEMON,
                headers = headers,
            )
            val deferred = CompletableDeferred<Pair<Int, ByteArray>>()
            httpWaiters[sid] = deferred
            httpBuffers[sid] = 0 to ByteArrayOutputStream()
            for (f in frames) sendBinary(f)
            val result = withTimeoutOrNull(8_000L) { deferred.await() }
            httpWaiters.remove(sid)
            httpBuffers.remove(sid)
            result != null && result.first in 200..299
        } catch (_: Exception) {
            false
        }
    }

    suspend fun voiceTurn(
        body: ByteArray,
        sessionId: String,
        onHeard: (String) -> Unit,
        onReply: (String) -> Unit,
    ): MuseVoiceOutcome {
        val t = transport ?: return MuseVoiceOutcome.Failed("Not connected to Muse")
        fun headers(accept: String): List<MuseHeader> = listOf(
            MuseHeader("x-request-id", "musedive-${UUID.randomUUID().toString().lowercase()}"),
            MuseHeader("x-app-id", "hatch-web"),
            MuseHeader("content-type", "application/json"),
            MuseHeader("accept", accept),
        )

        val turnLock = Any()
        val turn = MuseTurn(sessionId, ownsChat = true, replayScope = replayScope)
        val reader = MuseTurnReader(turn)
        val pending = ByteArrayOutputStream()
        val subscribed = AtomicBoolean(true)
        val spokenIds = HashSet<String>()
        var heardShown = ""
        var statusDeferred = CompletableDeferred<Int>()

        // Speaks each finished reply once and surfaces the note's transcription once.
        fun dispatch(events: List<MuseTurnEvent>) {
            if (events.isEmpty()) {
                var newHeard: String? = null
                synchronized(turnLock) {
                    if (reader.heard.isNotEmpty() && reader.heard != heardShown) {
                        heardShown = reader.heard
                        newHeard = reader.heard
                    }
                }
                if (newHeard != null) onHeard(newHeard!!)
                return
            }
            val replies = mutableListOf<String>()
            var newHeard: String? = null
            synchronized(turnLock) {
                for (event in events) {
                    when (event) {
                        is MuseTurnEvent.ReplyChanged -> {
                            val reply = event.value
                            if (reply.done && reply.text.isNotEmpty() && spokenIds.add(reply.messageId)) {
                                replies.add(reply.text)
                            }
                        }
                        is MuseTurnEvent.Status -> {
                            android.util.Log.d(
                                "MuseVoice",
                                "agent.status code=${event.value.activityCode} text=${event.value.activityText}",
                            )
                        }
                        MuseTurnEvent.TaskFinished -> {
                            android.util.Log.d("MuseVoice", "task finished")
                        }
                    }
                }
                if (reader.heard.isNotEmpty() && reader.heard != heardShown) {
                    heardShown = reader.heard
                    newHeard = reader.heard
                }
            }
            for (reply in replies) onReply(reply)
            if (newHeard != null) onHeard(newHeard!!)
        }

        fun consume(data: ByteArray) {
            if (data.isEmpty()) return
            val lines = mutableListOf<String>()
            synchronized(turnLock) {
                pending.write(data)
                val all = pending.toByteArray()
                var start = 0
                for (i in all.indices) {
                    if (all[i] == 0x0A.toByte()) {
                        lines.add(String(all, start, i - start, Charsets.UTF_8))
                        start = i + 1
                    }
                }
                if (start > 0) {
                    pending.reset()
                    if (start < all.size) {
                        pending.write(all, start, all.size - start)
                    }
                }
            }
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val event = try {
                    JSONObject(trimmed)
                } catch (_: Exception) {
                    null
                }
                if (event == null || event.optString("type") != "event") {
                    android.util.Log.d("MuseVoice", "unparsed row: ${trimmed.take(160)}")
                    continue
                }
                val events = synchronized(turnLock) {
                    try {
                        reader.take(event)
                    } catch (e: MuseTurnException) {
                        android.util.Log.w("MuseVoice", "turn bound exceeded: ${e.message}")
                        emptyList()
                    }
                }
                val payload = event.optJSONObject("payload")
                android.util.Log.d(
                    "MuseVoice",
                    "event=${event.optString("event")} seq=${event.opt("seq")} " +
                        "mid=${payload?.optString("message_id").orEmpty().take(8)} " +
                        "replyTo=${payload?.optString("reply_to_message_id").orEmpty().take(8)} " +
                        "status=${payload?.optString("status").orEmpty()} out=${events.size}",
                )
                dispatch(events)
            }
        }

        suspend fun openSubscription(): Long? {
            val subBody = JSONObject().put("session_id", sessionId).toString().toByteArray(Charsets.UTF_8)
            val (subId, subFrames) = try {
                t.encryptHttpRequest(
                    method = "POST",
                    path = "/chat/subscribe",
                    body = subBody,
                    service = MuseServiceType.DAEMON,
                    headers = headers("application/x-ndjson"),
                )
            } catch (_: Exception) {
                return null
            }
            statusDeferred = CompletableDeferred()
            subscribed.set(true)
            streamHandlers[subId] = { frame ->
                when (val p = frame.payload) {
                    is MuseServiceFrame.Payload.Response -> {
                        if (!statusDeferred.isCompleted) statusDeferred.complete(p.resp.status)
                        if (p.resp.status !in 200..299) subscribed.set(false)
                        consume(p.resp.body)
                        if (p.resp.endBody) subscribed.set(false)
                    }
                    is MuseServiceFrame.Payload.BodyChunk -> {
                        consume(p.chunk.data)
                        if (p.chunk.endBody) subscribed.set(false)
                    }
                    is MuseServiceFrame.Payload.Reset -> subscribed.set(false)
                    else -> {}
                }
            }
            return try {
                for (f in subFrames) sendBinary(f)
                subId
            } catch (_: Exception) {
                streamHandlers.remove(subId)
                null
            }
        }

        suspend fun closeSubscription(subId: Long) {
            streamHandlers.remove(subId)
            runCatching {
                val resetFrames = t.encryptReset(subId, reason = "subscription closed")
                for (f in resetFrames) sendBinary(f)
            }
        }

        var subId = openSubscription() ?: return MuseVoiceOutcome.Failed("Cannot start receiving the reply")
        var active = true
        try {
            val initialStatus = withTimeoutOrNull(4_000L) { statusDeferred.await() }
            val fresh = initialStatus == 404
            if (fresh) {
                // Muse doesn't know this side chat yet; the voice note itself creates it,
                // so the note goes first and the subscription reopens on it after the ack.
                closeSubscription(subId)
                active = false
            }
            // Replayed history is dropped by the reader until the ack binds this turn's
            // user message, and by the shared replay scope afterwards — no mute window.

            val (noteId, noteFrames) = try {
                t.encryptHttpRequest(
                    method = "POST",
                    path = "/chat/stream",
                    body = body,
                    service = MuseServiceType.DAEMON,
                    headers = headers("application/json"),
                )
            } catch (_: Exception) {
                return MuseVoiceOutcome.Failed("Cannot send your voice")
            }

            val deferred = CompletableDeferred<Pair<Int, ByteArray>>()
            httpWaiters[noteId] = deferred
            httpBuffers[noteId] = 0 to ByteArrayOutputStream()
            for (f in noteFrames) sendBinary(f)

            val ackResult = withTimeoutOrNull(20_000L) { deferred.await() }
            httpWaiters.remove(noteId)
            httpBuffers.remove(noteId)
            val status = ackResult?.first ?: 0
            val ackBody = ackResult?.second ?: ByteArray(0)
            val ackJson = try {
                JSONObject(String(ackBody, Charsets.UTF_8))
            } catch (_: Exception) {
                null
            }
            if (status !in 200..299 || ackJson == null) {
                return MuseVoiceOutcome.Failed(
                    if (status == 0) "No answer from Muse" else "Muse did not accept it ($status)",
                )
            }

            if (fresh) {
                val reopened = openSubscription()
                if (reopened == null) {
                    return MuseVoiceOutcome.Failed("Cannot start receiving the reply")
                }
                subId = reopened
                active = true
            }

            val ackEvents = synchronized(turnLock) {
                try {
                    reader.acknowledge(ackJson, fresh)
                } catch (e: MuseTurnException) {
                    android.util.Log.w("MuseVoice", "ack rejected: ${e.message}")
                    null
                }
            } ?: return MuseVoiceOutcome.Failed("Muse did not acknowledge the side chat")
            dispatch(ackEvents)

            // The turn ends when Muse's task goes terminal (settled) or goes quiet with
            // text already in hand (complete) — not on a fixed post-reply timer.
            val beganMs = System.currentTimeMillis()
            while (subscribed.get()) {
                delay(200L)
                val now = System.currentTimeMillis()
                val finished = synchronized(turnLock) {
                    turn.settled(now) || (reader.replyText().isNotEmpty() && turn.complete(now))
                }
                if (finished || now - beganMs >= TURN_LIMIT_MS) break
            }

            // Speak any reply text that never reached a done state (a partial answer).
            val partial = synchronized(turnLock) {
                turn.replyMap.values
                    .filter { it.text.isNotEmpty() && it.messageId !in spokenIds }
                    .map { it.text }
            }
            for (reply in partial) onReply(reply)

            val count = synchronized(turnLock) {
                turn.replyMap.values.count { it.text.isNotEmpty() }
            }
            return if (count == 0) MuseVoiceOutcome.NoReply else MuseVoiceOutcome.Replied(count)
        } finally {
            synchronized(turnLock) { turn.retire() }
            if (active) {
                closeSubscription(subId)
            } else {
                streamHandlers.remove(subId)
            }
        }
    }

    private fun handleAuxiliaryFrame(frame: MuseServiceFrame) {
        val sid = frame.streamId
        streamHandlers[sid]?.let { handler ->
            handler(frame)
            return
        }
        if (!httpWaiters.containsKey(sid)) return
        when (val p = frame.payload) {
            is MuseServiceFrame.Payload.Response -> {
                val entry = httpBuffers[sid] ?: (0 to ByteArrayOutputStream())
                entry.second.write(p.resp.body)
                val updated = p.resp.status to entry.second
                if (p.resp.endBody) {
                    httpBuffers.remove(sid)
                    httpWaiters.remove(sid)?.complete(updated.first to updated.second.toByteArray())
                } else {
                    httpBuffers[sid] = updated
                }
            }
            is MuseServiceFrame.Payload.BodyChunk -> {
                val entry = httpBuffers[sid] ?: (0 to ByteArrayOutputStream())
                entry.second.write(p.chunk.data)
                if (p.chunk.endBody) {
                    httpBuffers.remove(sid)
                    httpWaiters.remove(sid)?.complete(entry.first to entry.second.toByteArray())
                } else {
                    httpBuffers[sid] = entry
                }
            }
            is MuseServiceFrame.Payload.Reset -> {
                httpBuffers.remove(sid)
                httpWaiters.remove(sid)?.complete(0 to ByteArray(0))
            }
            else -> {}
        }
    }

    private fun processControlBytes(data: ByteArray): Outcome? {
        val messages = controlDecoder.feed(data)
        for (msg in messages) {
            val id = msg.optString("id", "")
            if (id == registerId && !msg.has("method")) {
                if (msg.has("error") || (msg.has("ok") && !msg.optBoolean("ok", true))) {
                    return Outcome.Forbidden
                }
                onRegistered()
                continue
            }
            val event = msg.optString("event", "")
            if (event == "link.unpaired" || event == "node.unpaired") {
                return Outcome.Unpaired
            }
            if (msg.optString("method", "") == "link.invoke") {
                handleInvoke(msg)
            }
        }
        return null
    }

    private fun handleInvoke(message: JSONObject) {
        val invokeId = message.optString("id", "")
        if (invokeId.isEmpty()) return
        val command = message.optString("command", "")
        if (command.isEmpty()) {
            invokeScope.launch {
                runCatching {
                    sendControl(
                        JSONObject()
                            .put("method", "link.result")
                            .put("id", invokeId)
                            .put("ok", false)
                            .put("error", "command must be a string")
                    )
                }
            }
            return
        }
        val params = message.optJSONObject("params") ?: JSONObject()
        if (command == "device.guide") {
            val reply = JSONObject()
                .put("method", "link.result")
                .put("id", invokeId)
                .put("ok", true)
                .put("payload", JSONObject().put("format", "markdown").put("guide", guide))
            invokeScope.launch { runCatching { sendControl(reply) } }
            return
        }
        invokeScope.launch {
            val result = try {
                onInvoke(command, params)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "execution error")
            }
            result.put("method", "link.result")
            result.put("id", invokeId)
            val encoded = MuseControlFraming.encode(result)
            if (encoded.size <= MuseControlFraming.MAX_CONTROL_MESSAGE_BYTES) {
                runCatching { sendControl(result) }
            } else {
                result.optJSONObject("payload")?.let { p ->
                    p.remove("data_base64")
                    p.put("image_omitted", "exceeded_256kb_budget")
                }
                runCatching { sendControl(result) }
            }
        }
    }

    private fun sendControl(obj: JSONObject) {
        val t = transport ?: throw IllegalStateException("not connected")
        val framed = MuseControlFraming.encode(obj)
        if (framed.size > MuseControlFraming.MAX_CONTROL_MESSAGE_BYTES) {
            throw IllegalArgumentException("control payload too large: ${framed.size}")
        }
        val wireFrames = t.encryptBodyChunk(controlStreamId, framed, MuseServiceType.GADGET, endBody = false)
        for (frame in wireFrames) sendBinary(frame)
    }

    private fun sendBinary(bytes: ByteArray) {
        webSocket?.send(bytes.toByteString())
    }
}
