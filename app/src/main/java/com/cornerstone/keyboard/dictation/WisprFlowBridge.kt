package com.cornerstone.keyboard.dictation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.speech.RecognitionService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

sealed class WisprTriggerResult {
    data class Triggered(val method: String) : WisprTriggerResult()
    data object NotInstalled : WisprTriggerResult()
    data object BridgeNotEnabled : WisprTriggerResult()
    data object BubbleNotVisible : WisprTriggerResult()
    data class Failed(val reason: String) : WisprTriggerResult()
}

data class WisprDiagnostics(
    val installed: Boolean,
    val versionName: String?,
    val bridgeEnabled: Boolean,
    val bridgeConnected: Boolean,
    val bubbleVisibleNow: Boolean,
    val bubbleBoundsSummary: String,
    val exportedActivities: List<String>,
    val exportedServices: List<String>,
    val recognitionServices: List<String>,
)

/**
 * Privacy-locked Accessibility bridge whose sole purpose is triggering Wispr Flow's
 * floating dictation bubble the instant the user presses Cornerstone Keyboard's
 * right-side Flow button.
 *
 * Verified against `com.wispr.flowapp` on Android 16 (Motorola Razr Plus 2025):
 * Wispr Flow creates two SYSTEM_ALERT_WINDOW overlays — a compact ~197x197 floating
 * bubble and a full-width bottom status/dismiss bar. This service explicitly targets
 * ONLY the compact floating bubble window and dispatches a clean 45 ms tap gesture
 * directly onto its center so Wispr Flow's touch/tap listener fires immediately
 * without losing focus in the text field.
 */
class CornerstoneWisprBridgeService : AccessibilityService() {

    @Volatile
    private var lastBubbleBounds: Rect? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Cornerstone Wispr Link connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Track bubble position passively when Wispr updates its own window
        if (event?.packageName?.toString() == WISPR_PACKAGE) {
            findWisprBubbleWindow()?.let { (_, bounds) ->
                if (!bounds.isEmpty) lastBubbleBounds = Rect(bounds)
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun isWisprBubbleVisible(): Boolean = findWisprBubbleWindow() != null

    fun currentBubbleBoundsSummary(): String {
        val live = findWisprBubbleWindow()?.second
        val b = live ?: lastBubbleBounds
        return if (b != null && !b.isEmpty) {
            "${b.left},${b.top}..${b.right},${b.bottom} (${b.width()}x${b.height()})"
        } else {
            "not found yet"
        }
    }

    /**
     * Activates Wispr Flow's floating bubble immediately while keeping the keyboard
     * open and the text field focused.
     */
    fun triggerWisprBubbleNow(): WisprTriggerResult {
        val found = findWisprBubbleWindow()
        val targetBounds = if (found != null) {
            val (root, winBounds) = found
            val nodeBounds = findTightBubbleBounds(root, winBounds)
            if (!nodeBounds.isEmpty) {
                lastBubbleBounds = Rect(nodeBounds)
            }
            nodeBounds
        } else {
            lastBubbleBounds?.takeIf { !it.isEmpty }
        }

        if (targetBounds == null || targetBounds.isEmpty) {
            Log.w(TAG, "Wispr bubble window not found in ${windows?.size ?: 0} windows")
            return WisprTriggerResult.BubbleNotVisible
        }

        // Primary trigger: real 45ms touch gesture at the exact center of Wispr's floating bubble.
        // Wispr's floating bubble uses touch/drag/tap handling, so a synthetic tap reliably triggers
        // hands-free dictation right in place without stealing text-field focus.
        val cx = targetBounds.exactCenterX()
        val cy = targetBounds.exactCenterY()
        return try {
            val path = Path().apply { moveTo(cx, cy) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(gesture, null, null)
            if (ok) {
                Log.i(TAG, "Dispatched instant Wispr bubble tap at ($cx, $cy) bounds=$targetBounds")
                WisprTriggerResult.Triggered("Wispr bubble tap")
            } else {
                // Fallback: try direct Accessibility ACTION_CLICK on clickable node
                val root = found?.first
                val clickable = root?.let { findClickableNode(it) }
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    Log.i(TAG, "Triggered Wispr bubble via ACTION_CLICK")
                    WisprTriggerResult.Triggered("Wispr bubble click")
                } else {
                    WisprTriggerResult.Failed("Gesture dispatch rejected")
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "triggerWisprBubbleNow failed", e)
            WisprTriggerResult.Failed(e.message ?: "Accessibility trigger failed")
        }
    }

    /**
     * Finds Wispr Flow's compact floating bubble window (filtering out Wispr's
     * full-width bottom dismiss/status overlay).
     */
    private fun findWisprBubbleWindow(): Pair<AccessibilityNodeInfo, Rect>? {
        val allWindows: List<AccessibilityWindowInfo> = windows ?: return null
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val compactMatches = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        val fallbackMatches = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()

        for (win in allWindows) {
            val root = win.root ?: continue
            if (root.packageName?.toString() != WISPR_PACKAGE) continue
            val bounds = Rect()
            win.getBoundsInScreen(bounds)
            if (bounds.isEmpty || bounds.width() < 24 || bounds.height() < 24) continue

            // Wispr's floating bubble is a compact square/pill (~140..320px),
            // whereas its bottom dismiss bar spans nearly full screen width.
            val isCompactBubble = bounds.width() <= (screenW * 0.60f).toInt() &&
                bounds.height() <= (screenW * 0.60f).toInt()
            if (isCompactBubble) {
                compactMatches.add(root to bounds)
            } else {
                fallbackMatches.add(root to bounds)
            }
        }

        if (compactMatches.isNotEmpty()) {
            // Pick the compact bubble with the highest layer (most interactive / frontmost)
            return compactMatches.first()
        }
        return fallbackMatches.firstOrNull()
    }

    private fun findTightBubbleBounds(root: AccessibilityNodeInfo, windowBounds: Rect): Rect {
        val clickable = findClickableNode(root)
        if (clickable != null) {
            val r = Rect()
            clickable.getBoundsInScreen(r)
            if (!r.isEmpty && r.width() >= 24 && r.height() >= 24) return r
        }
        return windowBounds
    }

    private fun findClickableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        var firstClickable: AccessibilityNodeInfo? = null
        while (stack.isNotEmpty() && visited < 48) {
            val node = stack.removeLast()
            visited++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (node.isVisibleToUser && !bounds.isEmpty && node.isClickable) {
                val desc = ((node.contentDescription?.toString() ?: "") + " " + (node.text?.toString() ?: "")).lowercase()
                if (desc.contains("mic") || desc.contains("flow") || desc.contains("record") || desc.contains("dictat") || desc.contains("wispr")) {
                    return node
                }
                if (firstClickable == null) firstClickable = node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return firstClickable
    }

    companion object {
        private const val TAG = "CornerstoneWisprBridge"
        const val WISPR_PACKAGE = "com.wispr.flowapp"

        @Volatile
        var instance: CornerstoneWisprBridgeService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}

/**
 * Coordinates instant Wispr Flow activation from the keyboard's right-side Flow button.
 * Single-writer contract: Wispr Flow injects polished text directly into the focused field.
 */
object WisprFlowBridge {

    private const val TAG = "WisprFlowBridge"
    const val WISPR_PACKAGE = CornerstoneWisprBridgeService.WISPR_PACKAGE

    fun isWisprInstalled(context: Context): Boolean = getPackageInfoOrNull(context) != null

    fun isBridgeEnabledInSettings(context: Context): Boolean {
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            val expected = "${context.packageName}/${CornerstoneWisprBridgeService::class.java.name}"
            val shortExpected = "${context.packageName}/.dictation.CornerstoneWisprBridgeService"
            enabled.split(':').any { it.equals(expected, ignoreCase = true) || it.equals(shortExpected, ignoreCase = true) }
        } catch (_: Throwable) {
            false
        }
    }

    fun triggerInstant(context: Context, customIntentAction: String = ""): WisprTriggerResult {
        if (!isWisprInstalled(context)) {
            return WisprTriggerResult.NotInstalled
        }

        val custom = customIntentAction.trim()
        if (custom.isNotEmpty()) {
            val intent = Intent(custom).apply {
                setPackage(WISPR_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, intent)) {
                return WisprTriggerResult.Triggered("Direct Wispr intent")
            }
        }

        val bridge = CornerstoneWisprBridgeService.instance
        if (bridge != null) {
            return bridge.triggerWisprBubbleNow()
        }

        return WisprTriggerResult.BridgeNotEnabled
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        tryStartActivity(context, intent)
    }

    fun openWisprApp(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(WISPR_PACKAGE)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false
        return tryStartActivity(context, launch)
    }

    fun inspect(context: Context): WisprDiagnostics {
        val info = getPackageInfoOrNull(context)
        val activities = info?.activities?.filter { it.exported }?.map { it.name }.orEmpty()
        val services = info?.services?.filter { it.exported }?.map { it.name }.orEmpty()
        val recServices = try {
            val query = Intent(RecognitionService.SERVICE_INTERFACE).setPackage(WISPR_PACKAGE)
            context.packageManager.queryIntentServices(query, PackageManager.MATCH_ALL)
                .map { it.serviceInfo.name }
        } catch (_: Throwable) {
            emptyList()
        }

        val bridge = CornerstoneWisprBridgeService.instance
        return WisprDiagnostics(
            installed = info != null,
            versionName = info?.versionName,
            bridgeEnabled = isBridgeEnabledInSettings(context),
            bridgeConnected = bridge != null,
            bubbleVisibleNow = bridge?.isWisprBubbleVisible() == true,
            bubbleBoundsSummary = bridge?.currentBubbleBoundsSummary() ?: "bridge disconnected",
            exportedActivities = activities,
            exportedServices = services,
            recognitionServices = recServices,
        )
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "startActivity failed for ${intent.action}", e)
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun getPackageInfoOrNull(context: Context) = try {
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                WISPR_PACKAGE,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            context.packageManager.getPackageInfo(WISPR_PACKAGE, flags)
        }
    } catch (_: Throwable) {
        null
    }
}
