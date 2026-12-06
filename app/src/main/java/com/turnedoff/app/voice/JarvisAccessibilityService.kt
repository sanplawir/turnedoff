package com.turnedoff.app.voice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * On-demand Android AccessibilityService for JARVIS cross-app UI automation.
 *
 * Security & Privacy:
 * - Does NOT monitor or log keystrokes, notifications, or screen content passively.
 * - Inspects the active window ONLY when explicitly invoked by [AppAutomationEngine]
 *   after a user-initiated JARVIS command.
 * - Always excludes `com.turnedoff.app`'s own floating overlay windows from inspection.
 */
class JarvisAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstanceRef.set(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately passive: zero background keylogging or passive scraping.
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        activeInstanceRef.compareAndSet(this, null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        activeInstanceRef.compareAndSet(this, null)
        super.onDestroy()
    }

    data class CapturedScreen(
        val packageName: String,
        val snapshots: List<UiNodeSnapshot>,
        private val rawNodes: List<AccessibilityNodeInfo>
    ) {
        fun rawNodeAt(index: Int): AccessibilityNodeInfo? = rawNodes.getOrNull(index)
    }

    fun captureActiveAppScreen(preferredPackage: String? = null): CapturedScreen? {
        val root = resolveTargetRoot(preferredPackage) ?: return null
        val pkg = root.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return null

        val snapshots = mutableListOf<UiNodeSnapshot>()
        val rawNodes = mutableListOf<AccessibilityNodeInfo>()

        fun traverse(node: AccessibilityNodeInfo?, clickableAncestorIdx: Int?, depth: Int) {
            if (node == null || depth > MAX_TREE_DEPTH || snapshots.size >= MAX_CAPTURED_NODES) return
            if (!node.isVisibleToUser) return

            val idx = snapshots.size
            val rect = Rect()
            runCatching { node.getBoundsInScreen(rect) }

            val nodePkg = node.packageName?.toString()?.trim().orEmpty().ifBlank { pkg }
            val selfClickable = node.isClickable
            val effectiveClickableAncestor = if (selfClickable) idx else clickableAncestorIdx

            val snapshot = UiNodeSnapshot(
                index = idx,
                packageName = nodePkg,
                className = node.className?.toString().orEmpty(),
                text = node.text?.toString().orEmpty(),
                contentDescription = node.contentDescription?.toString().orEmpty(),
                viewIdResourceName = node.viewIdResourceName.orEmpty(),
                isClickable = selfClickable,
                isEditable = node.isEditable,
                isScrollable = node.isScrollable,
                isPassword = node.isPassword,
                isFocused = node.isFocused,
                boundsLeft = rect.left,
                boundsTop = rect.top,
                boundsRight = rect.right,
                boundsBottom = rect.bottom,
                clickableAncestorIndex = if (selfClickable) null else clickableAncestorIdx
            )

            snapshots.add(snapshot)
            rawNodes.add(node)

            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                traverse(child, effectiveClickableAncestor, depth + 1)
                if (snapshots.size >= MAX_CAPTURED_NODES) break
            }
        }

        traverse(root, null, 0)
        return CapturedScreen(packageName = pkg, snapshots = snapshots, rawNodes = rawNodes)
    }

    private fun resolveTargetRoot(preferredPackage: String?): AccessibilityNodeInfo? {
        val appWindows = runCatching { windows }.getOrDefault(emptyList())
            .filter { win ->
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    win.root?.packageName?.toString() != packageName
            }

        if (!preferredPackage.isNullOrBlank()) {
            appWindows.firstOrNull { win ->
                win.root?.packageName?.toString().equals(preferredPackage, ignoreCase = true)
            }?.root?.let { return it }
        }

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null && activeRoot.packageName?.toString() != packageName) {
            return activeRoot
        }

        return appWindows.maxByOrNull { it.layer }?.root
    }

    suspend fun clickSnapshot(screen: CapturedScreen, snapshot: UiNodeSnapshot): Boolean {
        if (!AppSecurityPolicy.isSafeToInteract(snapshot)) {
            JarvisLog.w("APP_AUTO", "Blocked unsafe click on label=\"${snapshot.label}\" id=${snapshot.shortViewId}")
            return false
        }

        val directNode = screen.rawNodeAt(snapshot.index)
        if (directNode != null && snapshot.isClickable) {
            if (runCatching { directNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                JarvisLog.d("APP_AUTO", "ACTION_CLICK direct label=\"${snapshot.label}\" id=${snapshot.shortViewId}")
                return true
            }
        }

        val ancestorIdx = snapshot.clickableAncestorIndex
        if (ancestorIdx != null) {
            val ancestorNode = screen.rawNodeAt(ancestorIdx)
            val ancestorSnap = screen.snapshots.getOrNull(ancestorIdx)
            if (ancestorNode != null && (ancestorSnap == null || AppSecurityPolicy.isSafeToInteract(ancestorSnap))) {
                if (runCatching { ancestorNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    JarvisLog.d("APP_AUTO", "ACTION_CLICK ancestor idx=$ancestorIdx label=\"${snapshot.label}\"")
                    return true
                }
            }
        }

        // Gesture fallback for Compose / Flutter / WebView elements that ignore ACTION_CLICK
        if (snapshot.width > 0 && snapshot.height > 0 && snapshot.centerX > 0 && snapshot.centerY > 0) {
            JarvisLog.d("APP_AUTO", "Gesture tap fallback at (${snapshot.centerX},${snapshot.centerY}) label=\"${snapshot.label}\"")
            return tapAtCoordinates(snapshot.centerX.toFloat(), snapshot.centerY.toFloat())
        }
        JarvisLog.w("APP_AUTO", "Unable to click label=\"${snapshot.label}\" id=${snapshot.shortViewId}")
        return false
    }

    suspend fun setTextOnSnapshot(
        screen: CapturedScreen,
        snapshot: UiNodeSnapshot,
        text: String,
        submitIme: Boolean
    ): Boolean {
        if (AppSecurityPolicy.isSensitivePasswordField(snapshot)) return false
        if (AppSecurityPolicy.isBlockedSensitivePackage(snapshot.packageName)) return false

        val node = screen.rawNodeAt(snapshot.index) ?: return false
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setOk = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)

        JarvisLog.d("APP_AUTO", "ACTION_SET_TEXT text=\"$text\" ok=$setOk id=${snapshot.shortViewId}")
        if (!setOk) return false

        if (submitIme && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val imeOk = runCatching {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false)
            JarvisLog.d("APP_AUTO", "ACTION_IME_ENTER ok=$imeOk id=${snapshot.shortViewId}")
        }
        return true
    }

    fun scrollSnapshot(screen: CapturedScreen, snapshot: UiNodeSnapshot, forward: Boolean): Boolean {
        val node = screen.rawNodeAt(snapshot.index) ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return runCatching { node.performAction(action) }.getOrDefault(false)
    }

    fun performBackAction(): Boolean = runCatching {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }.getOrDefault(false)

    private suspend fun tapAtCoordinates(x: Float, y: Float): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = runCatching {
                dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
            }.getOrDefault(false)

            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    companion object {
        private const val MAX_TREE_DEPTH = 28
        private const val MAX_CAPTURED_NODES = 280
        private val activeInstanceRef = AtomicReference<JarvisAccessibilityService?>(null)

        fun getActiveInstance(): JarvisAccessibilityService? = activeInstanceRef.get()

        fun isEnabled(context: Context): Boolean {
            if (activeInstanceRef.get() != null) return true
            val enabledServices = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()
            val expected = ComponentName(context, JarvisAccessibilityService::class.java).flattenToString()
            val shortExpected = "${context.packageName}/${JarvisAccessibilityService::class.java.name}"
            return enabledServices.split(':').any { entry ->
                entry.equals(expected, ignoreCase = true) || entry.equals(shortExpected, ignoreCase = true)
            }
        }
    }
}
