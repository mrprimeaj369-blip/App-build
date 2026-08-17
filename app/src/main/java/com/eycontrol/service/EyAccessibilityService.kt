package com.eycontrol.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Path
import android.hardware.HardwareBuffer
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The single accessibility service that replaces every `adb shell ...`
 * primitive the Python side used to shell out to. Once the user turns
 * this ON in Settings > Accessibility, it runs continuously in the
 * background and exposes a tiny localhost-only HTTP API (see
 * LocalHttpServer) that ey_accessibility_bridge.py talks to instead of
 * spawning adb.
 */
class EyAccessibilityService : AccessibilityService(), LocalHttpServer.RequestHandler {

    private var httpServer: LocalHttpServer? = null

    @Volatile private var currentPackageName: String = ""
    @Volatile private var currentClassName: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        startForegroundNotice()
        httpServer = LocalHttpServer(PORT, this).also { it.start() }
        Log.i(TAG, "EY Accessibility Service connected, local server starting on port $PORT")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.let { currentPackageName = it.toString() }
            event.className?.let { currentClassName = it.toString() }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted by the system")
    }

    override fun onDestroy() {
        super.onDestroy()
        httpServer?.stop()
        httpServer = null
        instanceRef = null
    }

    // ---------------------------------------------------------------
    // LocalHttpServer.RequestHandler -- this is the whole "API surface"
    // ---------------------------------------------------------------

    override fun handle(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String
    ): LocalHttpServer.Response {
        return when {
            method == "GET" && path == "/health" -> jsonResponse(200, JSONObject().put("ok", true))

            method == "GET" && path == "/screen" -> {
                val json = JSONObject()
                    .put("package", currentPackageName)
                    .put("activity", currentClassName)
                jsonResponse(200, json)
            }

            method == "GET" && path == "/dump" -> {
                val root = rootInActiveWindow
                    ?: return jsonResponse(500, JSONObject().put("error", "no active window / root node null"))
                val xml = buildUiAutomatorXml(root)
                LocalHttpServer.Response(200, "text/xml; charset=utf-8", xml.toByteArray(Charsets.UTF_8))
            }

            method == "POST" && path == "/tap" -> {
                val obj = JSONObject(body.ifBlank { "{}" })
                if (!obj.has("x") || !obj.has("y")) {
                    return jsonResponse(400, JSONObject().put("error", "expected {\"x\":.., \"y\":..}"))
                }
                val x = obj.getDouble("x").toFloat()
                val y = obj.getDouble("y").toFloat()
                val ok = performTap(x, y)
                jsonResponse(if (ok) 200 else 500, JSONObject().put("ok", ok))
            }

            method == "POST" && path == "/type" -> {
                val obj = JSONObject(body.ifBlank { "{}" })
                if (!obj.has("text")) {
                    return jsonResponse(400, JSONObject().put("error", "expected {\"text\":\"..\"}"))
                }
                val text = obj.getString("text")
                val ok = performType(text)
                jsonResponse(if (ok) 200 else 500, JSONObject().put("ok", ok))
            }

            method == "GET" && path == "/screenshot" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    return jsonResponse(
                        501,
                        JSONObject().put("error", "screenshot requires Android 11 (API 30) or newer")
                    )
                }
                val png = takeScreenshotSync()
                    ?: return jsonResponse(500, JSONObject().put("error", "screenshot capture failed or timed out"))
                LocalHttpServer.Response(200, "image/png", png)
            }

            else -> jsonResponse(404, JSONObject().put("error", "unknown endpoint: $method $path"))
        }
    }

    // ---------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------

    private fun performTap(x: Float, y: Float): Boolean {
        val latch = CountDownLatch(1)
        var success = false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                success = true
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                success = false
                latch.countDown()
            }
        }, null)

        if (!dispatched) return false
        latch.await(3, TimeUnit.SECONDS)
        return success
    }

    private fun performType(text: String): Boolean {
        // Prefer the currently focused *input* node.
        var target: AccessibilityNodeInfo? = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        // Fall back to searching the active window for a focused/editable node.
        if (target == null) {
            val root = rootInActiveWindow
            target = root?.let { findFirstEditable(it) }
        }

        val node = target ?: return false
        val arguments = android.os.Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && (node.isFocused || true)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) return found
        }
        return null
    }

    private fun takeScreenshotSync(): ByteArray? {
        val latch = CountDownLatch(1)
        var result: ByteArray? = null
        val executor = Executors.newSingleThreadExecutor()

        takeScreenshot(
            android.view.Display.DEFAULT_DISPLAY,
            executor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshotResult: ScreenshotResult) {
                    try {
                        val hardwareBuffer: HardwareBuffer = screenshotResult.hardwareBuffer
                        val bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshotResult.colorSpace)
                        if (bitmap != null) {
                            val softwareBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                            val out = ByteArrayOutputStream()
                            softwareBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            result = out.toByteArray()
                            softwareBitmap.recycle()
                        }
                        hardwareBuffer.close()
                    } catch (e: Exception) {
                        Log.e(TAG, "screenshot processing failed: ${e.message}")
                    } finally {
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "screenshot failed with error code $errorCode")
                    latch.countDown()
                }
            }
        )

        latch.await(5, TimeUnit.SECONDS)
        executor.shutdownNow()
        return result
    }

    // ---------------------------------------------------------------
    // uiautomator-compatible XML dump
    // ---------------------------------------------------------------

    private fun buildUiAutomatorXml(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        sb.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n")
        sb.append("<hierarchy rotation=\"0\">\n")
        appendNode(root, sb, 1)
        sb.append("</hierarchy>\n")
        return sb.toString()
    }

    private fun appendNode(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        val indent = "  ".repeat(depth)

        sb.append(indent).append("<node")
        sb.append(" index=\"").append(0).append("\"")
        sb.append(" text=\"").append(xmlEscape(node.text?.toString() ?: "")).append("\"")
        sb.append(" resource-id=\"").append(xmlEscape(node.viewIdResourceName ?: "")).append("\"")
        sb.append(" class=\"").append(xmlEscape(node.className?.toString() ?: "")).append("\"")
        sb.append(" package=\"").append(xmlEscape(node.packageName?.toString() ?: "")).append("\"")
        sb.append(" content-desc=\"").append(xmlEscape(node.contentDescription?.toString() ?: "")).append("\"")
        sb.append(" checkable=\"").append(node.isCheckable).append("\"")
        sb.append(" checked=\"").append(node.isChecked).append("\"")
        sb.append(" clickable=\"").append(node.isClickable).append("\"")
        sb.append(" enabled=\"").append(node.isEnabled).append("\"")
        sb.append(" focusable=\"").append(node.isFocusable).append("\"")
        sb.append(" focused=\"").append(node.isFocused).append("\"")
        sb.append(" scrollable=\"").append(node.isScrollable).append("\"")
        sb.append(" long-clickable=\"").append(node.isLongClickable).append("\"")
        sb.append(" password=\"").append(node.isPassword).append("\"")
        sb.append(" selected=\"").append(node.isSelected).append("\"")
        sb.append(" bounds=\"[").append(bounds.left).append(",").append(bounds.top)
            .append("][").append(bounds.right).append(",").append(bounds.bottom).append("]\"")

        val childCount = node.childCount
        if (childCount == 0) {
            sb.append(" />\n")
            return
        }

        sb.append(">\n")
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            appendNode(child, sb, depth + 1)
        }
        sb.append(indent).append("</node>\n")
    }

    private fun xmlEscape(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }

    // ---------------------------------------------------------------
    // Foreground notice (Android requires a visible indicator for a
    // long-running background service on 8+; this is that indicator).
    // ---------------------------------------------------------------

    private fun startForegroundNotice() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "EY Control Service", NotificationManager.IMPORTANCE_MIN
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("EY Control Service")
            .setContentText("Ready for local control from EY / Termux")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .build()
        // Accessibility services surface this notice automatically once
        // running; no separate foreground service start call is required
        // on modern Android, but we still create the channel so the OS
        // has something sane to show if it needs to.
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun jsonResponse(status: Int, obj: JSONObject): LocalHttpServer.Response {
        return LocalHttpServer.Response(status, "application/json", obj.toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val PORT = 8737
        private const val TAG = "EyAccessibilityService"
        private const val CHANNEL_ID = "ey_control_service"
        private const val NOTIFICATION_ID = 1

        @Volatile private var instanceRef: WeakReference<EyAccessibilityService>? = null

        fun isServerRunning(): Boolean {
            val svc = instanceRef?.get() ?: return false
            return svc.httpServer?.isRunning() == true
        }
    }
}
