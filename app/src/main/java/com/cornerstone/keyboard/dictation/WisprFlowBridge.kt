package com.cornerstone.keyboard.dictation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.speech.RecognitionService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Live observed state of Wispr Flow's floating overlay (when the optional Accessibility bridge is active). */
enum class WisprOverlayState {
    HIDDEN,
    READY,
    LISTENING,
}

sealed class WisprTriggerResult {
    data class Triggered(
        val method: String,
        val requiresUserCompletion: Boolean = false,
    ) : WisprTriggerResult()
    data object AppLaunched : WisprTriggerResult()
    data object NotInstalled : WisprTriggerResult()
    data object BridgeNotEnabled : WisprTriggerResult()
    data object BubbleNotVisible : WisprTriggerResult()
    data class Failed(val reason: String) : WisprTriggerResult()
}

data class WisprDiagnostics(
    val installed: Boolean,
    val versionName: String?,
    val wisprAccessibilityEnabled: Boolean,
    val bridgeEnabled: Boolean,
    val bridgeConnected: Boolean,
    val bubbleVisibleNow: Boolean,
    val bubbleBoundsSummary: String,
    val exportedActivities: List<String>,
    val exportedServices: List<String>,
    val recognitionServices: List<String>,
)

/**
 * Optional legacy Accessibility bridge for Wispr Flow's floating bubble.
 *
 * This is not a verified public Wispr API. It is disabled by default in Cornerstone settings.
 * When explicitly enabled, it only targets a live, compact Wispr overlay. It never uses cached
 * coordinates and never falls back to Wispr's full-width status/dismiss bar.
 */
class CornerstoneWisprBridgeService : AccessibilityService() {

    private data class BubbleWindow(
        val root: AccessibilityNodeInfo,
        val bounds: Rect,
        val layer: Int,
    )

    @Volatile
    private var lastBubbleBounds: Rect? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        refreshOverlayState()
        Log.i(TAG, "Cornerstone Wispr Link connected (legacy mode)")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (pkg == WISPR_PACKAGE || event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            refreshOverlayState()
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        _overlayState.value = WisprOverlayState.HIDDEN
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        lastBubbleBounds = null
        _overlayState.value = WisprOverlayState.HIDDEN
        super.onDestroy()
    }

    fun refreshOverlayState(): WisprOverlayState {
        val allWindows: List<AccessibilityWindowInfo> = try {
            windows ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        var hasCompactBubble = false
        var hasExpandedRecordingBar = false
        var hasActiveListeningDesc = false
        var compactBounds: Rect? = null

        for (win in allWindows) {
            val root = win.root ?: continue
            if (root.packageName?.toString() != WISPR_PACKAGE) continue
            val bounds = Rect()
            win.getBoundsInScreen(bounds)
            if (bounds.isEmpty || bounds.width() < 24 || bounds.height() < 24) continue

            val isCompact = bounds.width() <= (screenW * 0.60f).toInt() &&
                bounds.height() <= (screenW * 0.60f).toInt()
            if (isCompact) {
                hasCompactBubble = true
                compactBounds = bounds
            } else if (bounds.width() >= (screenW * 0.72f).toInt() && bounds.height() in 60..(screenW * 0.60f).toInt()) {
                hasExpandedRecordingBar = true
            }
            if (hasActiveListeningNode(root)) {
                hasActiveListeningDesc = true
            }
        }
        if (compactBounds != null && !compactBounds.isEmpty) {
            lastBubbleBounds = Rect(compactBounds)
        }
        val next = classifyWisprOverlayState(hasCompactBubble, hasExpandedRecordingBar, hasActiveListeningDesc)
        _overlayState.value = next
        return next
    }

    private fun hasActiveListeningNode(root: AccessibilityNodeInfo): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 36) {
            val node = stack.removeLast()
            visited++
            if (node.isVisibleToUser) {
                val desc = ((node.contentDescription?.toString() ?: "") + " " +
                    (node.text?.toString() ?: "")).lowercase()
                if (desc.contains("listening") || desc.contains("recording") ||
                    desc.contains("stop dictat") || desc.contains("stop record") ||
                    desc.contains("cancel")
                ) {
                    return true
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return false
    }

    fun isWisprBubbleVisible(): Boolean = findWisprBubbleWindow() != null

    fun currentBubbleBoundsSummary(): String {
        val live = findWisprBubbleWindow()?.bounds
        val b = live ?: lastBubbleBounds
        return if (b != null && !b.isEmpty) {
            val suffix = if (live == null) " (last seen)" else ""
            "${b.left},${b.top}..${b.right},${b.bottom} (${b.width()}x${b.height()})$suffix"
        } else {
            "not found"
        }
    }

    /**
     * Dispatch a tap only to a currently visible compact bubble. The result means dispatch was
     * accepted, not that Wispr entered listening mode; Wispr remains the owner of that state.
     */
    fun triggerWisprBubbleNow(): WisprTriggerResult {
        val found = findWisprBubbleWindow() ?: return WisprTriggerResult.BubbleNotVisible
        val targetBounds = findTightBubbleBounds(found.root, found.bounds)
        if (targetBounds.isEmpty) return WisprTriggerResult.BubbleNotVisible

        val cx = targetBounds.exactCenterX()
        val cy = targetBounds.exactCenterY()
        return try {
            val path = Path().apply { moveTo(cx, cy) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    Log.i(TAG, "Wispr bubble gesture completed")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.w(TAG, "Wispr bubble gesture cancelled")
                }
            }
            val ok = dispatchGesture(gesture, callback, null)
            if (ok) {
                Log.i(TAG, "Dispatched Wispr bubble tap at ($cx, $cy), bounds=$targetBounds")
                WisprTriggerResult.Triggered("Wispr bubble tap dispatched")
            } else {
                // Only an explicitly identified Wispr control may receive ACTION_CLICK.
                val clickable = findClickableNode(found.root)
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    WisprTriggerResult.Triggered("Wispr bubble click dispatched")
                } else {
                    WisprTriggerResult.Failed("Gesture dispatch rejected")
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "triggerWisprBubbleNow failed", e)
            WisprTriggerResult.Failed(e.message ?: "Accessibility trigger failed")
        }
    }

    /** Find only a live compact Wispr overlay, choosing the frontmost layer. */
    private fun findWisprBubbleWindow(): BubbleWindow? {
        val allWindows: List<AccessibilityWindowInfo> = windows ?: return null
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val compactMatches = mutableListOf<BubbleWindow>()

        for (win in allWindows) {
            // Package names are checked before reading any node text or descriptions.
            val root = win.root ?: continue
            if (root.packageName?.toString() != WISPR_PACKAGE) continue
            val bounds = Rect()
            win.getBoundsInScreen(bounds)
            if (bounds.isEmpty || bounds.width() < 24 || bounds.height() < 24) continue

            val isCompactBubble = bounds.width() <= (screenW * 0.60f).toInt() &&
                bounds.height() <= (screenW * 0.60f).toInt()
            if (isCompactBubble) {
                compactMatches.add(BubbleWindow(root, bounds, win.layer))
            }
        }
        return compactMatches.maxByOrNull { it.layer }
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

    /** Return only a clickable node explicitly identifying Wispr's mic/flow/dictation control. */
    private fun findClickableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 48) {
            val node = stack.removeLast()
            visited++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (node.isVisibleToUser && !bounds.isEmpty && node.isClickable) {
                val desc = ((node.contentDescription?.toString() ?: "") + " " +
                    (node.text?.toString() ?: "")).lowercase()
                if (desc.contains("mic") || desc.contains("flow") || desc.contains("record") ||
                    desc.contains("dictat") || desc.contains("wispr")
                ) {
                    return node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "CornerstoneWisprBridge"
        const val WISPR_PACKAGE = "com.wispr.flowapp"

        @Volatile
        var instance: CornerstoneWisprBridgeService? = null
            private set

        private val _overlayState = MutableStateFlow(WisprOverlayState.HIDDEN)
        val overlayState: StateFlow<WisprOverlayState> = _overlayState.asStateFlow()

        fun isConnected(): Boolean = instance != null

        fun classifyWisprOverlayState(
            hasCompactBubble: Boolean,
            hasExpandedRecordingBar: Boolean,
            hasActiveListeningDesc: Boolean,
        ): WisprOverlayState = when {
            hasActiveListeningDesc || (hasCompactBubble && hasExpandedRecordingBar) -> WisprOverlayState.LISTENING
            hasCompactBubble -> WisprOverlayState.READY
            else -> WisprOverlayState.HIDDEN
        }
    }
}

/** Coordinates external Wispr Flow activation. Wispr owns its dictation text and stop state. */
object WisprFlowBridge {

    private const val TAG = "WisprFlowBridge"
    private const val WISPR_BUBBLE_URI = "wispr-flow://open"
    private const val WISPR_ACCESSIBILITY_SERVICE = "com.wispr.flowapp.service.FlowAccessibilityService"
    const val WISPR_PACKAGE = CornerstoneWisprBridgeService.WISPR_PACKAGE
    const val WISPR_BUBBLE_DEEP_LINK_METHOD = "Wispr Flow Bubble deep link"

    fun isWisprInstalled(context: Context): Boolean = getPackageInfoOrNull(context) != null

    fun isBridgeEnabledInSettings(context: Context): Boolean = isAccessibilityServiceEnabled(
        context,
        context.packageName,
        CornerstoneWisprBridgeService::class.java.name,
    )

    fun isWisprAccessibilityEnabled(context: Context): Boolean = isAccessibilityServiceEnabled(
        context,
        WISPR_PACKAGE,
        WISPR_ACCESSIBILITY_SERVICE,
    )

    private fun isAccessibilityServiceEnabled(
        context: Context,
        packageName: String,
        className: String,
    ): Boolean {
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            enabled.split(':').any { flattened ->
                val component = ComponentName.unflattenFromString(flattened)
                component != null && component.packageName == packageName &&
                    component.className == className
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Trigger Wispr using a user-supplied verified intent action when present, or the exported
     * bubble deep link verified on Wispr 2.9.1. Legacy Accessibility gestures are used only when
     * explicitly enabled. If the deep link is unavailable, launch the app without claiming that
     * dictation started.
     */
    fun triggerInstant(
        context: Context,
        customIntentAction: String = "",
        allowLegacyBubbleTap: Boolean = false,
    ): WisprTriggerResult {
        if (!isWisprInstalled(context)) return WisprTriggerResult.NotInstalled

        val custom = customIntentAction.trim()
        if (custom.isNotEmpty()) {
            val intent = Intent(custom).apply {
                setPackage(WISPR_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, intent)) {
                return WisprTriggerResult.Triggered(
                    method = "Direct Wispr intent",
                    requiresUserCompletion = true,
                )
            }
        }

        if (allowLegacyBubbleTap) {
            val bridge = CornerstoneWisprBridgeService.instance
            return if (bridge != null) {
                bridge.triggerWisprBubbleNow()
            } else {
                WisprTriggerResult.BridgeNotEnabled
            }
        }

        if (isWisprAccessibilityEnabled(context) && openWisprBubble(context)) {
            return WisprTriggerResult.Triggered(
                method = WISPR_BUBBLE_DEEP_LINK_METHOD,
                requiresUserCompletion = true,
            )
        }

        return if (openWisprApp(context)) {
            WisprTriggerResult.AppLaunched
        } else {
            WisprTriggerResult.Failed("Wispr Flow could not be opened")
        }
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        tryStartActivity(context, intent)
    }

    /** Open Wispr's exported bubble link. Wispr may show its home screen before the bubble. */
    fun openWisprBubble(context: Context): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(WISPR_BUBBLE_URI)).apply {
            setPackage(WISPR_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStartActivity(context, intent)
    }

    fun openWisprApp(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(WISPR_PACKAGE)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false
        return tryStartActivity(context, launch)
    }

    /** Optional Hold-to-Talk stop tap when legacy bubble bridge is explicitly enabled. */
    fun stopLegacyBubbleIfVisible(): Boolean {
        val bridge = CornerstoneWisprBridgeService.instance ?: return false
        if (!bridge.isWisprBubbleVisible()) return false
        return bridge.triggerWisprBubbleNow() is WisprTriggerResult.Triggered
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
            wisprAccessibilityEnabled = isWisprAccessibilityEnabled(context),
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
            if (intent.resolveActivity(context.packageManager) == null) return false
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
