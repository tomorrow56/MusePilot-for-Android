package gg.neighbor.musedive.controller

import android.util.Base64
import gg.neighbor.musedive.core.PilotPlan
import gg.neighbor.musedive.core.PlanText
import gg.neighbor.musedive.core.ScreenTextMatcher
import gg.neighbor.musedive.device.MuseBridge
import gg.neighbor.musedive.service.MuseDiveAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class PhoneController(
    private val museBridge: MuseBridge,
    private val isArmed: () -> Boolean,
    private val onActivityChange: (busy: Boolean, note: String) -> Unit,
) {
    private val gate = Mutex()

    suspend fun handle(command: String, params: JSONObject): JSONObject {
        if (command == "device.health") {
            return healthPayload()
        }
        return gate.withLock {
            onActivityChange(true, command)
            try {
                perform(command, params)
            } finally {
                onActivityChange(false, "")
            }
        }
    }

    private suspend fun perform(command: String, params: JSONObject): JSONObject {
        val svc = MuseDiveAccessibilityService.instance.value
            ?: return fail("Android not ready: enable MusePilot Accessibility Service in Settings -> Accessibility.")

        if (command != "phone.screen" && command != "camera.capture" && !isArmed()) {
            return fail("Android not ready: open MusePilot and tap \"Prepare and wait\" (準備して待機する).")
        }

        return when (command) {
            "camera.capture" -> captureCamera(svc, params)
            "phone.screen" -> captureScreen(svc, params)
            "phone.tap" -> tap(svc, params)
            "phone.type" -> type(svc, params)
            "phone.key" -> pressKey(svc, params)
            "phone.swipe" -> swipe(svc, params)
            "phone.open" -> openApp(svc, params)
            "phone.home" -> goHome(svc)
            "phone.back" -> goBack(svc)
            "phone.run" -> runPlan(svc, params)
            else -> fail("unknown command: $command")
        }
    }

    private fun healthPayload(): JSONObject {
        val svc = MuseDiveAccessibilityService.instance.value
        val dims = svc?.screenDimensions()
        val museState = museBridge.state.value
        return ok(
            JSONObject()
                .put("ready", svc != null && isArmed())
                .put("accessibility_enabled", svc != null)
                .put("screenshot_supported", MuseDiveAccessibilityService.canTakeScreenshots)
                .put("muse_connected", museState.connected)
                .put("platform", "android")
                .put("screen_width", dims?.widthDp ?: 0)
                .put("screen_height", dims?.heightDp ?: 0)
        )
    }

    private suspend fun captureCamera(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val quality = params.optDouble("quality", 0.65).toFloat()
        val jpeg = svc.captureScreenshotJpeg(quality)
            ?: return fail("screenshot unavailable (requires Android 11+ with AccessibilityService enabled)")
        val dims = svc.screenDimensions()
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val payload = JSONObject()
            .put("width", dims.widthDp)
            .put("height", dims.heightDp)
            .put("mime_type", "image/jpeg")
            .put("bytes", jpeg.size)
            .put("data_base64", b64)
        return ok(payload)
    }

    private suspend fun captureScreen(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val includeImage = params.optBoolean("include_image", true)
        val upload = params.optBoolean("upload", true)
        val dims = svc.screenDimensions()
        val elements = svc.readScreenElements()

        val payload = JSONObject()
            .put("width", dims.widthDp)
            .put("height", dims.heightDp)
            .put("texts", ScreenTextMatcher.toJsonArray(elements))

        if (includeImage || upload) {
            val jpeg = svc.captureScreenshotJpeg(0.65f)
            if (jpeg != null) {
                if (includeImage) {
                    payload.put("mime_type", "image/jpeg")
                    payload.put("bytes", jpeg.size)
                    payload.put("data_base64", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                }
                if (upload) {
                    val remotePath = "gadget-data/android-screen.jpg"
                    val uploaded = museBridge.uploadFile(remotePath, jpeg, "android-screen.jpg", "image/jpeg")
                    payload.put("uploaded", uploaded)
                    if (uploaded) payload.put("uploaded_path", remotePath)
                }
            } else {
                payload.put("screenshot_unavailable", true)
            }
        }
        return ok(payload)
    }

    private suspend fun tap(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val beforeElements = svc.readScreenElements()
        val beforeFp = ScreenTextMatcher.fingerprint(beforeElements)

        val targetX: Double
        val targetY: Double
        val label = params.optString("label", "").trim()
        if (label.isNotEmpty()) {
            val matches = ScreenTextMatcher.findMatches(beforeElements, label)
            val index = params.optInt("index", 0)
            val picked = matches.getOrNull(index)
                ?: return fail("label not found on screen: $label (matches=${matches.size})")
            targetX = picked.x
            targetY = picked.y
        } else if (params.has("x") && params.has("y")) {
            targetX = params.optDouble("x", Double.NaN)
            targetY = params.optDouble("y", Double.NaN)
            if (targetX.isNaN() || targetY.isNaN()) return fail("x and y must be numbers")
        } else {
            return fail("provide either label or x and y")
        }

        val doubleTap = params.optBoolean("double", false)
        val longPressMs = if (params.has("long_press_ms")) params.optLong("long_press_ms", 0L).takeIf { it > 0 } else null
        val tapped = svc.tap(targetX, targetY, doubleTap = doubleTap, longPressMs = longPressMs)
        if (!tapped) return fail("gesture dispatch failed at ($targetX, $targetY)")

        val settled = settleAfterAction(svc, params)
        val afterElements = svc.readScreenElements()
        val changed = ScreenTextMatcher.fingerprint(afterElements) != beforeFp
        return ok(
            JSONObject()
                .put("tapped_x", targetX)
                .put("tapped_y", targetY)
                .put("settled", settled)
                .put("screen_changed", changed)
                .put("texts", ScreenTextMatcher.toJsonArray(afterElements))
        )
    }

    private suspend fun type(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val text = params.optString("text", "")
        if (text.isEmpty()) return fail("text is required")

        val clear = params.optBoolean("clear", false)
        val enter = params.optBoolean("enter", false)
        val payload = JSONObject()

        // Optional focus tap before typing
        val label = params.optString("label", "").trim()
        if (label.isNotEmpty() || (params.has("x") && params.has("y"))) {
            val tapRes = tap(svc, params)
            if (!tapRes.optBoolean("ok", false)) return tapRes
            tapRes.optJSONObject("payload")?.let { p ->
                payload.put("tapped_x", p.optDouble("tapped_x"))
                payload.put("tapped_y", p.optDouble("tapped_y"))
            }
            delay(180L)
        }

        val (inserted, msg) = svc.typeText(text, clear = clear, enter = enter)
        if (!inserted) return fail(msg)

        val settled = svc.waitForSettle()
        val afterElements = svc.readScreenElements()
        payload
            .put("committed", true)
            .put("enter_sent", enter)
            .put("settled", settled)
            .put("texts", ScreenTextMatcher.toJsonArray(afterElements))
        return ok(payload)
    }

    private suspend fun pressKey(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val key = params.optString("key", "").trim().lowercase()
        if (key.isEmpty()) return fail("key is required")
        val beforeFp = ScreenTextMatcher.fingerprint(svc.readScreenElements())
        val success = when (key) {
            "home" -> svc.performHome()
            "back", "escape", "esc" -> svc.performBack()
            "recents", "overview" -> svc.performRecents()
            "notifications" -> svc.performNotifications()
            "enter", "return" -> svc.pressEnter()
            "backspace", "delete" -> svc.pressBackspace()
            else -> return fail("unsupported key on Android AccessibilityService: $key")
        }
        if (!success) return fail("key action failed: $key")
        val settled = svc.waitForSettle()
        val after = svc.readScreenElements()
        return ok(
            JSONObject()
                .put("key", key)
                .put("settled", settled)
                .put("screen_changed", ScreenTextMatcher.fingerprint(after) != beforeFp)
                .put("texts", ScreenTextMatcher.toJsonArray(after))
        )
    }

    private suspend fun swipe(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val dims = svc.screenDimensions()
        val beforeFp = ScreenTextMatcher.fingerprint(svc.readScreenElements())
        val direction = params.optString("direction", "").trim().lowercase()
        val durationMs = params.optLong("duration_ms", 320L)

        val (x1, y1, x2, y2) = if (direction.isNotEmpty()) {
            val cx = dims.widthDp * 0.5
            val cy = dims.heightDp * 0.5
            when (direction) {
                // "down" scrolls down (finger moves bottom -> top)
                "down" -> Quad(cx, dims.heightDp * 0.72, cx, dims.heightDp * 0.28)
                "up" -> Quad(cx, dims.heightDp * 0.28, cx, dims.heightDp * 0.72)
                "left" -> Quad(dims.widthDp * 0.80, cy, dims.widthDp * 0.20, cy)
                "right" -> Quad(dims.widthDp * 0.20, cy, dims.widthDp * 0.80, cy)
                else -> return fail("invalid direction: $direction (use down, up, left, right)")
            }
        } else if (params.has("from_x") && params.has("from_y") && params.has("to_x") && params.has("to_y")) {
            Quad(
                params.optDouble("from_x"),
                params.optDouble("from_y"),
                params.optDouble("to_x"),
                params.optDouble("to_y"),
            )
        } else {
            return fail("provide direction or from_x/from_y/to_x/to_y")
        }

        val okSwipe = svc.swipe(x1, y1, x2, y2, durationMs)
        if (!okSwipe) return fail("swipe gesture failed")
        val settled = svc.waitForSettle()
        val after = svc.readScreenElements()
        return ok(
            JSONObject()
                .put("settled", settled)
                .put("screen_changed", ScreenTextMatcher.fingerprint(after) != beforeFp)
                .put("texts", ScreenTextMatcher.toJsonArray(after))
        )
    }

    private suspend fun openApp(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val name = params.optString("name", "").trim()
        if (name.isEmpty()) return fail("name is required")
        val (launched, info) = svc.openApp(name)
        if (!launched) return fail(info)
        val settled = svc.waitForSettle(minDelayMs = 450L)
        val after = svc.readScreenElements()
        return ok(
            JSONObject()
                .put("opened", info)
                .put("settled", settled)
                .put("screen_changed", true)
                .put("texts", ScreenTextMatcher.toJsonArray(after))
        )
    }

    private suspend fun goHome(svc: MuseDiveAccessibilityService): JSONObject {
        val beforeFp = ScreenTextMatcher.fingerprint(svc.readScreenElements())
        if (!svc.performHome()) return fail("home action failed")
        val settled = svc.waitForSettle()
        val after = svc.readScreenElements()
        return ok(
            JSONObject()
                .put("settled", settled)
                .put("screen_changed", ScreenTextMatcher.fingerprint(after) != beforeFp)
                .put("texts", ScreenTextMatcher.toJsonArray(after))
        )
    }

    private suspend fun goBack(svc: MuseDiveAccessibilityService): JSONObject {
        val beforeFp = ScreenTextMatcher.fingerprint(svc.readScreenElements())
        if (!svc.performBack()) return fail("back action failed")
        val settled = svc.waitForSettle()
        val after = svc.readScreenElements()
        return ok(
            JSONObject()
                .put("settled", settled)
                .put("screen_changed", ScreenTextMatcher.fingerprint(after) != beforeFp)
                .put("texts", ScreenTextMatcher.toJsonArray(after))
        )
    }

    suspend fun executeLocalPlan(planText: String): JSONObject {
        val svc = MuseDiveAccessibilityService.instance.value
            ?: return fail("Enable MusePilot Accessibility Service first.")
        return runPlan(svc, JSONObject().put("plan", planText))
    }

    private suspend fun runPlan(svc: MuseDiveAccessibilityService, params: JSONObject): JSONObject {
        val planText = params.optString("plan", "")
        val plan = try {
            PlanText.parse(planText)
        } catch (e: PlanText.ParseException) {
            return ok(
                JSONObject()
                    .put("outcome", "blocked")
                    .put("reason", e.reason.code)
                    .put("line", e.line)
            )
        }

        var needsSeeAfterAction = false
        for ((idx, step) in plan.steps.withIndex()) {
            when (step) {
                PilotPlan.Step.Home -> {
                    if (!svc.performHome()) return planFailed(svc, "not_verified", idx, "home failed")
                    svc.waitForSettle()
                    needsSeeAfterAction = false
                }
                PilotPlan.Step.Back -> {
                    if (!svc.performBack()) return planFailed(svc, "not_verified", idx, "back failed")
                    svc.waitForSettle()
                    needsSeeAfterAction = true
                }
                is PilotPlan.Step.Open -> {
                    var opened = false
                    for (name in step.names) {
                        if (svc.openApp(name).first) {
                            opened = true
                            break
                        }
                    }
                    if (!opened) return planFailed(svc, "not_verified", idx, "app not found: ${step.names.joinToString(" | ")}")
                    svc.waitForSettle(minDelayMs = 450L)
                    needsSeeAfterAction = false
                }
                is PilotPlan.Step.Tap -> {
                    val found = findWithScroll(svc, step.labels)
                        ?: return planFailed(svc, "not_verified", idx, "label not found: ${step.labels.joinToString(" | ")}")
                    if (!svc.tap(found.x, found.y)) {
                        return planFailed(svc, "not_verified", idx, "tap failed")
                    }
                    svc.waitForSettle()
                    needsSeeAfterAction = true
                }
                is PilotPlan.Step.See -> {
                    val elements = svc.readScreenElements()
                    val matched = ScreenTextMatcher.findAny(elements, step.labels)
                    if (matched == null) {
                        return planFailed(svc, "not_verified", idx, "expected text not visible: ${step.labels.joinToString(" | ")}")
                    }
                    needsSeeAfterAction = false
                }
                is PilotPlan.Step.Scroll -> {
                    val dims = svc.screenDimensions()
                    val cx = dims.widthDp * 0.5
                    val okScroll = if (step.direction == PilotPlan.Direction.DOWN) {
                        svc.swipe(cx, dims.heightDp * 0.72, cx, dims.heightDp * 0.28)
                    } else {
                        svc.swipe(cx, dims.heightDp * 0.28, cx, dims.heightDp * 0.72)
                    }
                    if (!okScroll) return planFailed(svc, "not_verified", idx, "scroll failed")
                    svc.waitForSettle()
                    needsSeeAfterAction = true
                }
                is PilotPlan.Step.Wait -> {
                    delay((step.seconds * 1000.0).toLong())
                }
                is PilotPlan.Step.Type -> {
                    val (typed, err) = svc.typeText(step.text, clear = false, enter = false)
                    if (!typed) return planFailed(svc, "not_verified", idx, err)
                    svc.waitForSettle()
                    needsSeeAfterAction = true
                }
                PilotPlan.Step.Enter -> {
                    if (!svc.pressEnter()) return planFailed(svc, "not_verified", idx, "enter failed")
                    svc.waitForSettle()
                    needsSeeAfterAction = true
                }
            }
        }

        val finalTexts = svc.readScreenElements()
        val outcome = if (needsSeeAfterAction) "not_verified" else "verified"
        return ok(
            JSONObject()
                .put("outcome", outcome)
                .put("settled", true)
                .put("texts", ScreenTextMatcher.toJsonArray(finalTexts))
        )
    }

    private suspend fun findWithScroll(
        svc: MuseDiveAccessibilityService,
        labels: List<String>,
    ): gg.neighbor.musedive.core.ScreenElement? {
        ScreenTextMatcher.findAny(svc.readScreenElements(), labels)?.let { return it }
        val dims = svc.screenDimensions()
        val cx = dims.widthDp * 0.5
        repeat(4) {
            svc.swipe(cx, dims.heightDp * 0.75, cx, dims.heightDp * 0.25)
            svc.waitForSettle()
            ScreenTextMatcher.findAny(svc.readScreenElements(), labels)?.let { return it }
        }
        return null
    }

    private fun planFailed(
        svc: MuseDiveAccessibilityService,
        outcome: String,
        stepIndex: Int,
        reason: String,
    ): JSONObject = ok(
        JSONObject()
            .put("outcome", outcome)
            .put("failed_step", stepIndex)
            .put("reason", reason)
            .put("settled", true)
            .put("texts", ScreenTextMatcher.toJsonArray(svc.readScreenElements()))
    )

    private suspend fun settleAfterAction(svc: MuseDiveAccessibilityService, params: JSONObject): Boolean {
        val waitS = if (params.has("wait_s")) params.optDouble("wait_s", Double.NaN) else Double.NaN
        if (!waitS.isNaN() && waitS in 0.1..5.0) {
            delay((waitS * 1000.0).toLong())
            return true
        }
        return svc.waitForSettle()
    }

    private fun ok(payload: JSONObject): JSONObject =
        JSONObject().put("ok", true).put("payload", payload)

    private fun fail(error: String): JSONObject =
        JSONObject().put("ok", false).put("error", error)

    private data class Quad(val x1: Double, val y1: Double, val x2: Double, val y2: Double)
}
