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
        p.lineTo(x, y + 1f) // a zero-length contour is rejected on some devices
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

    /**
     * Press-and-hold at the source, move to the target, release — a real drag-and-drop,
     * for matching, ordering and slider questions. Endpoints are snapped to the nearest
     * draggable element when one is close, to correct the model's coordinate drift.
     */
    fun dragBlocking(x1: Float, y1: Float, x2: Float, y2: Float, screenW: Int): Boolean {
        val from = snapDraggable(x1, y1, screenW)
        val to = snapDraggable(x2, y2, screenW)
        // Hold at the source, then the continuation must START exactly where the hold ended.
        val holdEndY = from[1] + 1f
        val hold = Path()
        hold.moveTo(from[0], from[1])
        hold.lineTo(from[0], holdEndY)
        val press = GestureDescription.StrokeDescription(hold, 0, 500, true)
        if (!dispatchBlocking(GestureDescription.Builder().addStroke(press).build(), 500)) {
            return false
        }
        val move = Path()
        move.moveTo(from[0], holdEndY)
        move.lineTo(to[0], to[1])
        val release = press.continueStroke(move, 0, 600, false)
        return dispatchBlocking(GestureDescription.Builder().addStroke(release).build(), 600)
    }

    private fun snapDraggable(x: Float, y: Float, screenW: Int): FloatArray {
        val maxD = (screenW * 0.08f).let { (it * it).toLong() }
        var best: Rect? = null
        var bestD = Long.MAX_VALUE
        val r = Rect()
        for (node in allNodes()) {
            if (!node.isLongClickable && !node.isClickable) continue
            node.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) continue
            val cx = r.exactCenterX()
            val cy = r.exactCenterY()
            val d = ((cx - x) * (cx - x) + (cy - y) * (cy - y)).toLong()
            if (d < bestD) {
                bestD = d
                best = Rect(r)
            }
        }
        return if (best != null && bestD <= maxD) {
            floatArrayOf(best.exactCenterX(), best.exactCenterY())
        } else {
            floatArrayOf(x, y)
        }
    }

    private fun norm(s: String?): String =
        (s ?: "").replace(Regex("\\s+"), " ").trim()

    /** Clicks the on-screen element whose text matches, after a dropdown/list has opened. */
    fun clickByText(text: String): Boolean {
        val needle = norm(text)
        if (needle.isEmpty()) return false
        val nodes = allNodes()
        val r = Rect()
        // Exact (normalized) match first, then a contains match.
        for (exact in booleanArrayOf(true, false)) {
            for (node in nodes) {
                val t = norm(node.text?.toString())
                val cd = norm(node.contentDescription?.toString())
                if (t.isEmpty() && cd.isEmpty()) continue
                val hit = if (exact) {
                    t == needle || cd == needle
                } else {
                    t.contains(needle) || cd.contains(needle)
                }
                if (!hit) continue
                // Prefer a real touch on the matching element (works on web content too).
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) return tapBlocking(r.exactCenterX(), r.exactCenterY())
                var n: AccessibilityNodeInfo? = node.parent
                while (n != null) {
                    n.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) return tapBlocking(r.exactCenterX(), r.exactCenterY())
                    n = n.parent
                }
            }
        }
        return false
    }

    /** Finds an editable field at (x, y) without tapping it. */
    /** Roots of every open window except our own overlays — so dropdown popups are included. */
    private fun roots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                val root = w.root ?: continue
                if (root.packageName == packageName) continue // skip StudyLens' own overlays
                out.add(root)
            }
        } catch (e: Exception) {
            // windows not available; fall through
        }
        if (out.isEmpty()) {
            rootInActiveWindow?.let { if (it.packageName != packageName) out.add(it) }
        }
        return out
    }

    private fun allNodes(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayList<AccessibilityNodeInfo>(roots())
        var visited = 0
        while (stack.isNotEmpty() && visited < 6000) {
            val node = stack.removeAt(stack.size - 1)
            visited++
            out.add(node)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
        return out
    }

    private fun dist2(r: Rect, x: Int, y: Int): Long {
        val cx = r.exactCenterX()
        val cy = r.exactCenterY()
        val dx = (cx - x).toLong()
        val dy = (cy - y).toLong()
        return dx * dx + dy * dy
    }

    /**
     * Taps the real clickable/checkable element at (or nearest to) the model's point.
     * Vision models are imprecise at pixels, so we snap to the actual control instead of
     * tapping blind. Prefers ACTION_CLICK on the element (exact), then a tap on its center,
     * then a raw tap at the given point.
     */
    fun smartTap(x: Int, y: Int, screenW: Int): Boolean {
        val maxDist2 = (screenW * 0.1f).let { (it * it).toLong() }
        var contained: AccessibilityNodeInfo? = null
        var containedArea = Long.MAX_VALUE
        var nearest: AccessibilityNodeInfo? = null
        var nearestD = Long.MAX_VALUE
        val r = Rect()
        for (node in allNodes()) {
            if (!node.isClickable && !node.isCheckable) continue
            node.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) continue
            if (r.contains(x, y)) {
                val area = r.width().toLong() * r.height().toLong()
                if (area < containedArea) {
                    containedArea = area
                    contained = node
                }
            } else {
                val d = dist2(r, x, y)
                if (d < nearestD) {
                    nearestD = d
                    nearest = node
                }
            }
        }
        // Use a REAL touch at the element center, not ACTION_CLICK: a dispatched tap works on
        // web content inside a browser (where ACTION_CLICK often silently does nothing) and the
        // user sees the control actually react.
        val target = contained ?: (if (nearestD <= maxDist2) nearest else null)
        if (target != null) {
            target.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) return tapBlocking(r.exactCenterX(), r.exactCenterY())
        }
        return tapBlocking(x.toFloat(), y.toFloat())
    }

    /** Smallest editable node containing the point, else the nearest one within ~12% of width. */
    fun findEditableAt(x: Int, y: Int, screenW: Int = 0): AccessibilityNodeInfo? {
        var contained: AccessibilityNodeInfo? = null
        var containedArea = Long.MAX_VALUE
        var nearest: AccessibilityNodeInfo? = null
        var nearestD = Long.MAX_VALUE
        val r = Rect()
        for (node in allNodes()) {
            if (!node.isEditable) continue
            node.getBoundsInScreen(r)
            if (r.contains(x, y)) {
                val area = r.width().toLong() * r.height().toLong()
                if (area < containedArea) {
                    containedArea = area
                    contained = node
                }
            } else {
                val d = dist2(r, x, y)
                if (d < nearestD) {
                    nearestD = d
                    nearest = node
                }
            }
        }
        if (contained != null) return contained
        if (screenW > 0 && nearestD <= (screenW * 0.12f).let { (it * it).toLong() }) return nearest
        return null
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
