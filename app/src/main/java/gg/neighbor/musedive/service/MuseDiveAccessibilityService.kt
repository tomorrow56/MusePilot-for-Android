package gg.neighbor.musedive.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import gg.neighbor.musedive.core.ScreenElement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ScreenDimensions(
    val widthDp: Int,
    val heightDp: Int,
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
)

class MuseDiveAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastEventTimeMs: Long = 0L

    var overlay: MuseOverlayController? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = MuseOverlayController(this)
        _instance.value = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventTimeMs = System.currentTimeMillis()
    }

    override fun onInterrupt() {
        // Nothing to release
    }

    override fun onUnbind(intent: Intent?): Boolean {
        overlay?.hide()
        overlay = null
        if (_instance.value === this) {
            _instance.value = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        overlay?.hide()
        overlay = null
        if (_instance.value === this) {
            _instance.value = null
        }
        super.onDestroy()
    }

    fun screenDimensions(): ScreenDimensions {
        val dm = resources.displayMetrics
        val density = if (dm.density > 0f) dm.density else 1f
        val widthPx = dm.widthPixels
        val heightPx = dm.heightPixels
        return ScreenDimensions(
            widthDp = (widthPx / density).roundToInt(),
            heightDp = (heightPx / density).roundToInt(),
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
        )
    }

    /**
     * Waits until accessibility events quiet down (max 2.0s) so newly opened screens settle.
     */
    suspend fun waitForSettle(minDelayMs: Long = 220L, quietMs: Long = 350L, maxWaitMs: Long = 2_000L): Boolean {
        delay(minDelayMs)
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val idle = System.currentTimeMillis() - lastEventTimeMs
            if (idle >= quietMs) return true
            delay(80L)
        }
        return false
    }

    fun readScreenElements(): List<ScreenElement> {
        val dims = screenDimensions()
        val density = dims.density
        val result = mutableListOf<ScreenElement>()
        val seen = HashSet<String>()

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 40) return
            if (node.isVisibleToUser) {
                val rawText = node.text?.toString()?.trim().orEmpty()
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val label = rawText.ifEmpty { rawDesc }
                if (label.isNotEmpty()) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.right > 0 && rect.bottom > 0) {
                        val cx = rect.exactCenterX() / density
                        val cy = rect.exactCenterY() / density
                        val w = rect.width() / density
                        val h = rect.height() / density
                        if (w >= 1f && h >= 1f) {
                            val key = "$label@${(cx / 4).roundToInt()},${(cy / 4).roundToInt()}"
                            if (seen.add(key)) {
                                result.add(
                                    ScreenElement(
                                        text = label,
                                        x = cx.toDouble(),
                                        y = cy.toDouble(),
                                        w = w.toDouble(),
                                        h = h.toDouble(),
                                        clickable = node.isClickable,
                                        editable = node.isEditable,
                                    )
                                )
                            }
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                visit(child, depth + 1)
            }
        }

        val root = rootInActiveWindow
        if (root != null) {
            visit(root, 0)
        }
        return result.sortedWith(compareBy<ScreenElement>({ (it.y / 12.0).toInt() }, { it.x }))
    }

    suspend fun tap(
        xDp: Double,
        yDp: Double,
        doubleTap: Boolean = false,
        longPressMs: Long? = null,
    ): Boolean {
        val dims = screenDimensions()
        val px = (xDp * dims.density).toFloat().coerceIn(1f, (dims.widthPx - 1).toFloat())
        val py = (yDp * dims.density).toFloat().coerceIn(1f, (dims.heightPx - 1).toFloat())
        val duration = longPressMs?.coerceIn(100L, 2_000L) ?: 60L

        overlay?.animateTap(px, py)
        delay(120L)

        val firstOk = dispatchSingleStroke(px, py, px, py, duration)
        if (!firstOk) return false
        if (doubleTap && longPressMs == null) {
            delay(90L)
            return dispatchSingleStroke(px, py, px, py, 60L)
        }
        return true
    }

    suspend fun swipe(
        fromXDp: Double,
        fromYDp: Double,
        toXDp: Double,
        toYDp: Double,
        durationMs: Long = 320L,
    ): Boolean {
        val dims = screenDimensions()
        val x1 = (fromXDp * dims.density).toFloat().coerceIn(1f, (dims.widthPx - 1).toFloat())
        val y1 = (fromYDp * dims.density).toFloat().coerceIn(1f, (dims.heightPx - 1).toFloat())
        val x2 = (toXDp * dims.density).toFloat().coerceIn(1f, (dims.widthPx - 1).toFloat())
        val y2 = (toYDp * dims.density).toFloat().coerceIn(1f, (dims.heightPx - 1).toFloat())
        val dur = durationMs.coerceIn(100L, 2_000L)
        overlay?.animateSwipe(x1, y1, x2, y2, dur)
        return dispatchSingleStroke(x1, y1, x2, y2, dur)
    }

    private suspend fun dispatchSingleStroke(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
    ): Boolean = withContext(Dispatchers.Main) {
        val path = Path().apply {
            moveTo(x1, y1)
            if (x1 != x2 || y1 != y2) lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val result = CompletableDeferred<Boolean>()
        val started = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    result.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    result.complete(false)
                }
            },
            null,
        )
        if (!started) return@withContext false
        withTimeoutOrNull(durationMs + 3_000L) { result.await() } ?: false
    }

    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun performNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    suspend fun typeText(text: String, clear: Boolean, enter: Boolean): Pair<Boolean, String> =
        withContext(Dispatchers.Main) {
            val target = findEditableTarget()
                ?: return@withContext false to "no editable or focused text field found"

            val existing = if (!clear && target.text != null) {
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) target.hintText?.toString() else null
                val current = target.text.toString()
                if (hint != null && current == hint) "" else current
            } else {
                ""
            }
            val desired = existing + text

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, desired)
            }
            var inserted = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

            if (!inserted) {
                // Fallback: Clipboard paste
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("musedive", desired))
                    if (clear) {
                        val selArgs = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
                        }
                        target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                    }
                    inserted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
            }

            if (!inserted) return@withContext false to "failed to insert text into field"

            if (enter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                delay(120L)
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            true to "ok"
        }

    suspend fun pressEnter(): Boolean = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext false
        val target = findEditableTarget() ?: return@withContext false
        target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    suspend fun pressBackspace(): Boolean = withContext(Dispatchers.Main) {
        val target = findEditableTarget() ?: return@withContext false
        val current = target.text?.toString().orEmpty()
        if (current.isEmpty()) return@withContext true
        val trimmed = current.dropLast(1)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, trimmed)
        }
        target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditableTarget(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused

        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 30) return null
            if (node.isEditable && node.isFocused) return node
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                search(child, depth + 1)?.let { return it }
            }
            return null
        }
        search(root, 0)?.let { return it }

        fun firstEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 30) return null
            if (node.isEditable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                firstEditable(child, depth + 1)?.let { return it }
            }
            return null
        }
        return firstEditable(root, 0) ?: focused
    }

    fun openApp(name: String): Pair<Boolean, String> {
        val query = name.trim()
        if (query.isEmpty()) return false to "app name is empty"

        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val aliases = expandAppAliases(query).map { it.lowercase() }

        // 1. Exact package name match
        apps.firstOrNull { it.activityInfo.packageName.equals(query, ignoreCase = true) }?.let { ri ->
            return launchPackage(ri.activityInfo.packageName, ri.loadLabel(pm).toString())
        }

        // 2. Exact display label match (including EN/JA aliases)
        apps.firstOrNull { ri ->
            val label = ri.loadLabel(pm).toString().trim().lowercase()
            aliases.any { it == label }
        }?.let { ri ->
            return launchPackage(ri.activityInfo.packageName, ri.loadLabel(pm).toString())
        }

        // 3. Substring match on display label or package name
        apps.firstOrNull { ri ->
            val label = ri.loadLabel(pm).toString().trim().lowercase()
            val pkg = ri.activityInfo.packageName.lowercase()
            aliases.any { alias -> label.contains(alias) || pkg.contains(alias) }
        }?.let { ri ->
            return launchPackage(ri.activityInfo.packageName, ri.loadLabel(pm).toString())
        }

        return false to "app not found: $query"
    }

    private fun launchPackage(packageName: String, label: String): Pair<Boolean, String> {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: return false to "cannot create launch intent for $packageName"
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            startActivity(launch)
            true to label
        } catch (e: Exception) {
            false to "failed to launch $label: ${e.message}"
        }
    }

    private fun expandAppAliases(name: String): List<String> {
        val lower = name.lowercase()
        val extra = when (lower) {
            "settings", "設定" -> listOf("Settings", "設定", "com.android.settings")
            "camera", "カメラ" -> listOf("Camera", "カメラ")
            "clock", "時計" -> listOf("Clock", "時計")
            "calendar", "カレンダー" -> listOf("Calendar", "カレンダー")
            "calculator", "電卓" -> listOf("Calculator", "電卓")
            "contacts", "連絡先" -> listOf("Contacts", "連絡先")
            "phone", "電話" -> listOf("Phone", "電話")
            "messages", "メッセージ" -> listOf("Messages", "メッセージ")
            "photos", "フォト" -> listOf("Photos", "フォト")
            "files", "ファイル" -> listOf("Files", "ファイル")
            else -> emptyList()
        }
        return (listOf(name) + extra).distinct()
    }

    suspend fun captureScreenshotJpeg(quality: Float = 0.65f): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val q = (quality.coerceIn(0.3f, 0.85f) * 100f).roundToInt()
        overlay?.setHiddenForScreenshot(true)
        delay(45L)
        return try {
            val deferred = CompletableDeferred<ByteArray?>()
            withContext(Dispatchers.Main) {
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                try {
                                    val hwBitmap = Bitmap.wrapHardwareBuffer(
                                        screenshot.hardwareBuffer,
                                        screenshot.colorSpace,
                                    )
                                    screenshot.hardwareBuffer.close()
                                    if (hwBitmap == null) {
                                        deferred.complete(null)
                                        return
                                    }
                                    val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap.recycle()
                                    val scaled = scaleBitmapForTransport(swBitmap, maxEdge = 1080)
                                    if (scaled !== swBitmap) swBitmap.recycle()
                                    val out = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                                    scaled.recycle()
                                    deferred.complete(out.toByteArray())
                                } catch (_: Exception) {
                                    deferred.complete(null)
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                deferred.complete(null)
                            }
                        },
                    )
                } catch (_: Exception) {
                    deferred.complete(null)
                }
            }
            withTimeoutOrNull(8_000L) { deferred.await() }
        } finally {
            overlay?.setHiddenForScreenshot(false)
        }
    }

    private fun scaleBitmapForTransport(src: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxEdge) return src
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val w = max(1, (src.width * ratio).roundToInt())
        val h = max(1, (src.height * ratio).roundToInt())
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    companion object {
        private val _instance = MutableStateFlow<MuseDiveAccessibilityService?>(null)
        val instance: StateFlow<MuseDiveAccessibilityService?> = _instance.asStateFlow()

        val canTakeScreenshots: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    }
}
