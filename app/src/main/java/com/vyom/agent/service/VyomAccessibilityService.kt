package com.vyom.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.vyom.agent.model.ScrollDirection

class VyomAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: VyomAccessibilityService? = null
            private set

        val isEnabled: Boolean
            get() = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    fun lockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    fun takeScreenshotAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun scroll(direction: ScrollDirection, amount: Int = 1): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()

        val (startX, startY, endX, endY) = when (direction) {
            ScrollDirection.DOWN -> listOf(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.25f)
            ScrollDirection.UP -> listOf(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.78f)
            ScrollDirection.LEFT -> listOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f)
            ScrollDirection.RIGHT -> listOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f)
        }

        val count = amount.coerceIn(1, 5)
        var dispatched = true
        for (i in 0 until count) {
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val startTime = i * 320L
            val stroke = GestureDescription.StrokeDescription(path, startTime, 280L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatched = dispatchGesture(gesture, null, null) && dispatched
        }
        return dispatched
    }

    fun tapByText(target: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val q = target.lowercase().trim()
        val node = findNodeByText(root, q) ?: return false

        // Try direct node click or nearest clickable ancestor
        var clickable: AccessibilityNodeInfo? = node
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }

        // Fallback: dispatch tap gesture at node center
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
            val stroke = GestureDescription.StrokeDescription(path, 0, 80L)
            return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
        return false
    }

    fun typeIntoFocused(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findNodeByText(node: AccessibilityNodeInfo?, query: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = node.text?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        if (text.contains(query) || desc.contains(query)) return node
        for (i in 0 until node.childCount) {
            val found = findNodeByText(node.getChild(i), query)
            if (found != null) return found
        }
        return null
    }
}
