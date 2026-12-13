package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Accessibility Service powering NAIRO's screen reading and hands-free device control.
 */
class NairoAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        Log.i(TAG, "NairoAccessibilityService connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Track the most recent foreground package name for quick context awareness.
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            lastObservedPackage = pkg
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "NairoAccessibilityService interrupted.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        Log.i(TAG, "NairoAccessibilityService unbound.")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    /**
     * Extracts visible screen text, content descriptions, interactive labels, and active app info
     * into a clean, compact representation for Gemini to read or summarize.
     */
    fun extractScreenText(): String {
        val root = rootInActiveWindow
            ?: return "Unable to inspect the current screen (no active window available)."

        val pkgName = root.packageName?.toString() ?: lastObservedPackage ?: "unknown"
        val appLabel = resolveAppLabel(pkgName)

        val lines = mutableListOf<String>()
        lines.add("Active App: $appLabel ($pkgName)")

        val seenLines = HashSet<String>()
        val nodeCounter = intArrayOf(0)

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_TRAVERSAL_DEPTH || nodeCounter[0] >= MAX_NODES) return
            nodeCounter[0]++

            if (node.isVisibleToUser) {
                val text = node.text?.toString()?.trim().orEmpty()
                val contentDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.trim().orEmpty()
                } else {
                    ""
                }

                val primaryLabel = when {
                    text.isNotEmpty() && contentDesc.isNotEmpty() && !contentDesc.equals(text, ignoreCase = true) ->
                        "$text ($contentDesc)"
                    text.isNotEmpty() -> text
                    contentDesc.isNotEmpty() -> contentDesc
                    hint.isNotEmpty() -> "Hint: $hint"
                    else -> ""
                }

                if (primaryLabel.isNotEmpty()) {
                    val tags = buildList {
                        if (node.isEditable) add("Input")
                        else if (node.isClickable) add("Button")
                        if (node.isCheckable) {
                            add(if (node.isChecked) "Checked" else "Unchecked")
                        }
                    }
                    val prefix = if (tags.isNotEmpty()) "[${tags.joinToString(",")}] " else ""
                    val formatted = "$prefix$primaryLabel"
                    if (seenLines.add(formatted)) {
                        lines.add(formatted)
                    }
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (nodeCounter[0] >= MAX_NODES) break
                val child = node.getChild(i)
                if (child != null) {
                    traverse(child, depth + 1)
                    recycleSafely(child)
                }
            }
        }

        traverse(root, 0)

        if (lines.size <= 1) {
            lines.add("No readable text elements were detected on this screen.")
        }

        val result = lines.joinToString(separator = "\n")
        return if (result.length > MAX_SCREEN_TEXT_CHARS) {
            result.take(MAX_SCREEN_TEXT_CHARS) + "\n…(truncated)"
        } else {
            result
        }
    }

    /**
     * Executes system-level global navigation actions (Back, Home, Recents, Notifications, etc.).
     */
    fun performNavigationAction(action: String): Boolean {
        val globalAction = when (action.trim().uppercase()) {
            "BACK" -> GLOBAL_ACTION_BACK
            "HOME" -> GLOBAL_ACTION_HOME
            "RECENTS" -> GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
            "POWER_DIALOG" -> GLOBAL_ACTION_POWER_DIALOG
            "LOCK_SCREEN" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                GLOBAL_ACTION_LOCK_SCREEN
            } else {
                return false
            }
            "TAKE_SCREENSHOT" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                GLOBAL_ACTION_TAKE_SCREENSHOT
            } else {
                return false
            }
            else -> return false
        }
        return performGlobalAction(globalAction)
    }

    /**
     * Searches visible nodes matching [targetText] (by text or contentDescription) and clicks the
     * matching node or its nearest clickable ancestor.
     */
    fun clickElementByText(targetText: String): Boolean {
        val query = targetText.trim()
        if (query.isEmpty()) return false
        val root = rootInActiveWindow ?: return false

        val exactMatch = findNodeByText(root, query, exact = true)
        val match = exactMatch ?: findNodeByText(root, query, exact = false) ?: return false

        var clickableNode: AccessibilityNodeInfo? = match
        var hops = 0
        while (clickableNode != null && !clickableNode.isClickable && hops < 5) {
            clickableNode = clickableNode.parent
            hops++
        }

        val target = clickableNode ?: match
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /**
     * Scrolls the current screen in the requested direction ("UP", "DOWN", "LEFT", "RIGHT").
     */
    fun scrollScreen(direction: String): Boolean {
        val dir = direction.trim().uppercase()
        val root = rootInActiveWindow
        val scrollableNode = root?.let { findScrollableNode(it) }

        if (scrollableNode != null) {
            val action = when (dir) {
                "DOWN", "FORWARD", "RIGHT" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                "UP", "BACKWARD", "LEFT" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
            if (scrollableNode.performAction(action)) {
                return true
            }
        }

        // Gesture fallback if no scrollable container responded to semantic scroll
        return performScrollGesture(dir)
    }

    /**
     * Sets text into the currently focused input field or the first visible editable text field.
     */
    fun typeTextInFocusedField(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditableNode(root)
            ?: return false

        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Launches an installed app whose launcher label matches [appName].
     */
    fun openAppByName(appName: String): Boolean {
        val query = appName.trim()
        if (query.isEmpty()) return false

        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        val exact = resolveInfos.firstOrNull {
            it.loadLabel(pm).toString().equals(query, ignoreCase = true)
        }
        val partial = exact ?: resolveInfos.firstOrNull {
            it.loadLabel(pm).toString().contains(query, ignoreCase = true)
        } ?: return false

        val launchIntent = pm.getLaunchIntentForPackage(partial.activityInfo.packageName)
            ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(launchIntent)
        return true
    }

    private fun resolveAppLabel(pkgName: String): String {
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(pkgName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(pkgName, 0)
            }
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            pkgName
        }
    }

    private fun findNodeByText(
        root: AccessibilityNodeInfo,
        query: String,
        exact: Boolean
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val current = queue.removeFirst()
            visited++

            if (current.isVisibleToUser) {
                val text = current.text?.toString()?.trim().orEmpty()
                val desc = current.contentDescription?.toString()?.trim().orEmpty()
                val matched = if (exact) {
                    text.equals(query, ignoreCase = true) || desc.equals(query, ignoreCase = true)
                } else {
                    text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true)
                }
                if (matched) {
                    return current
                }
            }

            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return null
    }

    private fun findScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val current = queue.removeFirst()
            visited++
            if (current.isVisibleToUser && current.isScrollable) {
                return current
            }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return null
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val current = queue.removeFirst()
            visited++
            if (current.isVisibleToUser && current.isEditable) {
                return current
            }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return null
    }

    private fun performScrollGesture(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val path = Path()

        when (direction) {
            "UP", "BACKWARD" -> {
                path.moveTo(w * 0.5f, h * 0.30f)
                path.lineTo(w * 0.5f, h * 0.75f)
            }
            "LEFT" -> {
                path.moveTo(w * 0.25f, h * 0.5f)
                path.lineTo(w * 0.80f, h * 0.5f)
            }
            "RIGHT" -> {
                path.moveTo(w * 0.80f, h * 0.5f)
                path.lineTo(w * 0.25f, h * 0.5f)
            }
            else -> { // DOWN / FORWARD
                path.moveTo(w * 0.5f, h * 0.75f)
                path.lineTo(w * 0.5f, h * 0.30f)
            }
        }

        val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun recycleSafely(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "NairoAccessibility"
        private const val MAX_TRAVERSAL_DEPTH = 32
        private const val MAX_NODES = 280
        private const val MAX_SCREEN_TEXT_CHARS = 4500

        @Volatile
        var instance: NairoAccessibilityService? = null
            private set

        @Volatile
        var lastObservedPackage: String? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
