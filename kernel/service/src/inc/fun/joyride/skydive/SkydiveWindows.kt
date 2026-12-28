package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.PowerManager
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.accessibility.*
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.StartWidget
import kotlin.math.roundToInt

class SkydiveWindows : AccessibilityService() {
    companion object {
        var instance: SkydiveWindows? = null
            private set
    }
    override fun onServiceConnected() {
        instance = this
        // Restore RS7ride if Android killed the previous process before the session could end.
        StartWidget.refresh(this)
        android.os.Handler(android.os.Looper.getMainLooper()).post { MainActivity.update() }
    }
    override fun onUnbind(intent: Intent): Boolean {
        dismissEndAlert()
        binding = null
        instance = null
        SkydiveForeground.active?.end()
        MainActivity.update()
        return super.onUnbind(intent)
    }
    override fun onInterrupt() { SkydiveForeground.active?.end() }
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val active = SkydiveForeground.active ?: return
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) active.interruptInput()
        active.observe()
    }

    // The non-interactive pill outlives the foreground session.
    private var endAlert: View? = null

    internal fun dismissEndAlert() {
        val banner = endAlert ?: return
        endAlert = null
        if (banner.parent != null) getSystemService(WindowManager::class.java)?.removeViewImmediate(banner)
    }

    internal fun keepEndPill(pill: View, durationMs: Long) {
        dismissEndAlert()
        endAlert = pill
        pill.postDelayed({ if (endAlert === pill) dismissEndAlert() }, durationMs)
    }

    // Some editors offer an Android input connection without exposing a view tree.
    // A new input session retires old pictures, even for two fields in the same window.
    class Binding(val window: Int, val app: String) {
        fun matches(id: Int, pkg: String?, type: Int) =
            window == id && app.isNotBlank() && app == pkg &&
                type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && !SkydiveEditor.sensitive(type)
    }
    private var binding: Binding? = null

    internal fun clearBinding() { binding = null }

    override fun onCreateInputMethod() = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val active = SkydiveForeground.active ?: return
            val window = windows.firstOrNull { it.isFocused }
            binding = if (window != null && window.isActive && attribute.packageName != null)
                Binding(window.id, attribute.packageName) else null
            active.observe()
        }
        override fun onFinishInput() {
            super.onFinishInput()
            binding = null
            SkydiveForeground.active?.observe()
        }
    }

    data class Target(val id: Int, val app: String, val keyboard: Int?, val editor: AccessibilityNodeInfo?,
                      val input: Binding? = null)
    fun target(): Target? {
        if (instance !== this || getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !getSystemService(PowerManager::class.java)!!.isInteractive) return null
        val all = windows
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (focused.displayId != 0) return null
        if (binding?.window != focused.id) binding = null
        val root = focused.root
        // A system window must identify itself through its tree, never a stale editor binding.
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val input = if (root == null) {
            val bound = binding ?: return null
            val ime = inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !bound.matches(focused.id, info.packageName, info.inputType)) return null
            bound
        } else null
        val pkg = root?.packageName?.toString() ?: input?.app ?: return null
        if (pkg == packageName || !navigationAllowed(focused.type, pkg, root)) return null
        val field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && (field.isPassword || SkydiveEditor.sensitive(field.inputType))) return null
        return Target(focused.id, pkg, all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { it.isEditable }, input)
    }

    private fun focusedRoot(): Pair<String, AccessibilityNodeInfo>? {
        if (instance !== this || getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !getSystemService(PowerManager::class.java)!!.isInteractive) return null
        val focused = windows.firstOrNull { it.isFocused } ?: return null
        if (focused.displayId != 0) return null
        val root = focused.root ?: return null
        val pkg = root.packageName?.toString() ?: return null
        if (pkg == packageName || !navigationAllowed(focused.type, pkg, root)) return null
        return pkg to root
    }

    fun uiSnapshot(captureWidth: Int, captureHeight: Int): String {
        if (captureWidth <= 0 || captureHeight <= 0) return ""
        val screen = getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds ?: return ""
        if (screen.width() <= 0 || screen.height() <= 0) return ""
        val (pkg, root) = focusedRoot() ?: return ""
        val lines = ArrayList<String>(48)
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        var visited = 0
        val rect = Rect()
        while (pending.isNotEmpty() && visited < 250 && lines.size < 50) {
            val node = pending.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(pending::addLast)
            }
            val editable = node.isEditable
            val clickable = node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val scrollable = node.isScrollable || node.actionList.any {
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            val label = node.nodeLabel()
            if (!editable && !clickable && !scrollable && (label.isNullOrEmpty() || node.childCount > 0)) continue
            node.getBoundsInScreen(rect)
            val (cx, cy) = scaledCenter(rect, screen, captureWidth, captureHeight) ?: continue
            val flags = buildString {
                if (editable) append('E')
                if (clickable) append('C')
                if (scrollable) append('S')
                if (node.isFocused) append('F')
                if (isEmpty()) append('T')
            }
            val desc = label ?: node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: node.className?.toString()?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
            if (desc != null) lines.add("[$flags] \"$desc\" @($cx,$cy)")
            else if (editable || scrollable) lines.add("[$flags] @($cx,$cy)")
        }
        if (lines.isEmpty()) return "app=$pkg (${captureWidth}x$captureHeight)"
        return "app=$pkg (${captureWidth}x$captureHeight)\n" + lines.joinToString("\n")
    }

    internal fun findEditableNode(): AccessibilityNodeInfo? {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isVisibleToUser && focused.isEnabled && focused.isEditable &&
            !focused.isPassword && !SkydiveEditor.sensitive(focused.inputType)) {
            return focused
        }
        val (_, root) = focusedRoot() ?: return null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty() && visited < 250) {
            val node = pending.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            if (node.isEnabled && node.isEditable && !node.isPassword && !SkydiveEditor.sensitive(node.inputType)) {
                return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(pending::addLast)
            }
        }
        return null
    }

    internal fun findNodeByText(query: String): AccessibilityNodeInfo? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val (_, root) = focusedRoot() ?: return null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        var visited = 0
        var exactInteractive: AccessibilityNodeInfo? = null
        var exactAny: AccessibilityNodeInfo? = null
        var partialInteractive: AccessibilityNodeInfo? = null
        var partialAny: AccessibilityNodeInfo? = null
        while (pending.isNotEmpty() && visited < 250) {
            val node = pending.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(pending::addLast)
            }
            val label = node.nodeLabel() ?: continue
            val interactive = node.isClickable || node.isEditable ||
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            if (label.equals(q, ignoreCase = true)) {
                if (interactive) { exactInteractive = node; break }
                if (exactAny == null) exactAny = node
            } else if (label.contains(q, ignoreCase = true)) {
                if (interactive && partialInteractive == null) partialInteractive = node
                if (partialAny == null) partialAny = node
            }
        }
        return exactInteractive ?: exactAny ?: partialInteractive ?: partialAny
    }

    internal fun nodeCenter(
        node: AccessibilityNodeInfo,
        captureWidth: Int,
        captureHeight: Int,
        screen: Rect
    ): Pair<Int, Int>? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return scaledCenter(rect, screen, captureWidth, captureHeight)
    }

    private fun scaledCenter(
        rect: Rect,
        screen: Rect,
        captureWidth: Int,
        captureHeight: Int
    ): Pair<Int, Int>? {
        if (captureWidth <= 0 || captureHeight <= 0 || screen.width() <= 0 || screen.height() <= 0) return null
        if (!rect.intersect(screen) || rect.width() <= 0 || rect.height() <= 0) return null
        val cx = (((rect.centerX() - screen.left) * captureWidth) / screen.width().toFloat())
            .roundToInt().coerceIn(0, captureWidth - 1)
        val cy = (((rect.centerY() - screen.top) * captureHeight) / screen.height().toFloat())
            .roundToInt().coerceIn(0, captureHeight - 1)
        return cx to cy
    }

    private fun AccessibilityNodeInfo.nodeLabel(): String? {
        val raw = listOf(text, contentDescription, hintText)
            .firstOrNull { !it.isNullOrBlank() }?.toString() ?: return null
        return raw.replace('\n', ' ').replace('\r', ' ').trim().take(48).takeIf { it.isNotEmpty() }
    }
}

// Match specific panel contents because System UI also owns confirmation dialogs.
private val systemPanelIds = listOf(
    "notification_stack_scroller", "qs_panel", "quick_settings_panel",
    "volume_panel_expand_view_contents"
)

private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
    if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() })
        return true

    // Compose exposes VolumePanel on a virtual node that Android's ID search can miss.
    // Look only near the root so unrelated dialogs never require a full tree walk.
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(this)
    var remaining = 24
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
        for (i in 0 until minOf(node.childCount, remaining)) {
            remaining--
            node.getChild(i)?.let(pending::addLast)
        }
    }
    return false
}

internal fun navigationAllowed(type: Int, pkg: String, root: AccessibilityNodeInfo?): Boolean {
    if (type != AccessibilityWindowInfo.TYPE_APPLICATION && type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
    return when (pkg) {
        "com.android.systemui" -> root?.isNavigationPanel() == true
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller" -> false
        else -> type == AccessibilityWindowInfo.TYPE_APPLICATION
    }
}
