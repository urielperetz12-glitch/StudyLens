package com.studylens.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Accessibility service used only by auto mode. All public "Blocking" methods
 * must be called from a worker thread (never the main thread).
 */
class TapService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TapService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed: we only act on request.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun dispatchBlocking(gesture: GestureDescription, timeoutMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        main.post {
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    latch.countDown()
                }
            }, null)
            if (!dispatched) latch.countDown()
        }
        latch.await(timeoutMs + 3000, TimeUnit.MILLISECONDS)
        return ok
    }

    fun tapBlocking(x: Float, y: Float): Boolean {
        val p = Path()
        p.moveTo(x, y)
        val stroke = GestureDescription.StrokeDescription(p, 0, 60)
        return dispatchBlocking(GestureDescription.Builder().addStroke(stroke).build(), 60)
    }

    /**
     * Scrolls the content up by ~53% of the screen with no fling: the finger moves,
     * then rests for a moment before lifting, so the page stops exactly there.
     * A predictable, larger step = fewer auto-mode rounds = fewer API calls.
     */
    fun scrollDownBlocking(screenW: Int, screenH: Int): Boolean {
        val x = screenW * 0.5f
        val yStart = screenH * 0.78f
        val yEnd = screenH * 0.25f
        val move = Path()
        move.moveTo(x, yStart)
        move.lineTo(x, yEnd)
        val first = GestureDescription.StrokeDescription(move, 0, 600, true)
        if (!dispatchBlocking(GestureDescription.Builder().addStroke(first).build(), 600)) return false
        val rest = Path()
        rest.moveTo(x, yEnd)
        rest.lineTo(x, yEnd - 1f)
        val second = first.continueStroke(rest, 0, 300, false)
        return dispatchBlocking(GestureDescription.Builder().addStroke(second).build(), 300)
    }

    /** Finds an editable field at (x, y) without tapping it. */
    fun findEditableAt(x: Int, y: Int): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        val r = Rect()
        var visited = 0
        while (stack.isNotEmpty() && visited < 4000) {
            val node = stack.removeAt(stack.size - 1)
            visited++
            node.getBoundsInScreen(r)
            if (!r.contains(x, y)) continue
            if (node.isEditable) {
                val area = r.width().toLong() * r.height().toLong()
                if (area < bestArea) {
                    best = node
                    bestArea = area
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
        return best
    }

    fun focusedEditable(): AccessibilityNodeInfo? {
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return if (focused != null && focused.isEditable) focused else null
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun isKeyboardShown(): Boolean = try {
        windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    } catch (e: Exception) {
        false
    }

    /** Presses Back only if the soft keyboard is actually open (so we never leave the page). */
    fun hideKeyboardIfShown(): Boolean {
        if (!isKeyboardShown()) return false
        performGlobalAction(GLOBAL_ACTION_BACK)
        return true
    }
}
