package com.pankaj.emi

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Universal Accessibility Engine — kisi ek package tak limited nahi.
 * Screenshot (Android 11+ takeScreenshot) + UI tree dono deta hai,
 * aur tap/type/swipe/scroll/back/home/openApp actions karta hai.
 */
class EmiAccessibilityService : AccessibilityService() {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Agent loop khud poll karta hai, yahan kuch karne ki zarurat nahi
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        screenshotExecutor.shutdown()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    fun currentPackage(): String? {
        return try {
            rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Screenshot: JPEG, max width 720px, quality 65, Base64
    // ------------------------------------------------------------------

    suspend fun takeScreenshotJpegBase64(maxWidthPx: Int = 720, quality: Int = 65): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val bitmap = takeScreenshotBitmap() ?: return null
        return withContext(Dispatchers.Default) {
            try {
                val scaled = scaleDown(bitmap, maxWidthPx)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (scaled !== bitmap) scaled.recycle()
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (e: Exception) {
                null
            } finally {
                bitmap.recycle()
            }
        }
    }

    private suspend fun takeScreenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val displayId = try {
            val dm = getSystemService(DisplayManager::class.java)
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.displayId ?: 0
        } catch (e: Exception) {
            0
        }
        return suspendCancellableCoroutine<Bitmap?> { cont ->
            try {
                takeScreenshot(
                    displayId,
                    screenshotExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(
                            screenshotBuffer: android.accessibilityservice.ScreenshotHardwareBuffer
                        ) {
                            try {
                                val wrapped = Bitmap.wrapHardwareBuffer(
                                    screenshotBuffer.hardwareBuffer,
                                    screenshotBuffer.colorSpace
                                )
                                // Hardware bitmap compress nahi hota — pehle ARGB copy banao
                                val copy = if (wrapped != null &&
                                    wrapped.config == Bitmap.Config.HARDWARE
                                ) {
                                    wrapped.copy(Bitmap.Config.ARGB_8888, true)
                                } else {
                                    wrapped
                                }
                                screenshotBuffer.close()
                                if (cont.isActive) cont.resume(copy)
                            } catch (e: Exception) {
                                try { screenshotBuffer.close() } catch (_: Exception) {}
                                if (cont.isActive) cont.resume(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun scaleDown(src: Bitmap, maxWidthPx: Int): Bitmap {
        if (src.width <= maxWidthPx) return src
        val scale = maxWidthPx.toFloat() / src.width.toFloat()
        val newH = max(1, (src.height * scale).toInt())
        return Bitmap.createScaledBitmap(src, maxWidthPx, newH, true)
    }

    // ------------------------------------------------------------------
    // UI tree: clickable/editable elements ka compact JSON
    // ------------------------------------------------------------------

    fun getUiTreeJson(maxNodes: Int = 80): String {
        val rootNode = rootInActiveWindow
            ?: return JSONObject()
                .put("package", "")
                .put("nodes", JSONArray())
                .toString()

        val arr = JSONArray()
        val count = intArrayOf(0)
        collectNodes(rootNode, arr, count, maxNodes, depth = 0)

        return JSONObject()
            .put("package", rootNode.packageName?.toString() ?: "")
            .put("nodes", arr)
            .toString()
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: JSONArray,
        count: IntArray,
        maxNodes: Int,
        depth: Int
    ) {
        if (count[0] >= maxNodes || depth > 14) return

        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val interesting = node.isClickable || node.isEditable || node.isScrollable ||
            text.isNotBlank() || desc.isNotBlank()

        if (interesting) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0) {
                val cx = (bounds.left + bounds.right) / 2
                val cy = (bounds.top + bounds.bottom) / 2
                out.put(
                    JSONObject()
                        .put("text", text.take(80))
                        .put("desc", desc.take(80))
                        .put("clazz", node.className?.toString()?.substringAfterLast('.') ?: "")
                        .put("clickable", node.isClickable)
                        .put("editable", node.isEditable)
                        .put("bounds", JSONArray().put(bounds.left).put(bounds.top)
                            .put(bounds.right).put(bounds.bottom))
                        .put("center", JSONArray().put(cx).put(cy))
                )
                count[0]++
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodes(child, out, count, maxNodes, depth + 1)
        }
    }

    // ------------------------------------------------------------------
    // Gestures: tap / swipe / scroll
    // ------------------------------------------------------------------

    suspend fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchPath(path, 90L)
    }

    suspend fun tap(x: Int, y: Int): Boolean = tap(x.toFloat(), y.toFloat())

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatchPath(path, durationMs)
    }

    /** direction: "up" | "down" | "left" | "right" */
    suspend fun scroll(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val cx = metrics.widthPixels / 2f
        val cy = metrics.heightPixels / 2f
        val dx = metrics.widthPixels * 0.18f
        val dy = metrics.heightPixels * 0.30f
        return when (direction.lowercase()) {
            "up" -> swipe(cx, cy + dy, cx, cy - dy)
            "left" -> swipe(cx + dx, cy, cx - dx, cy)
            "right" -> swipe(cx - dx, cy, cx + dx, cy)
            else -> swipe(cx, cy - dy, cx, cy + dy) // default: down
        }
    }

    private suspend fun dispatchPath(path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()

        // Agar pehla gesture busy mile to ek baar retry karo
        repeat(2) { attempt ->
            val result = withTimeoutOrNull(2200) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val started = dispatchGesture(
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
                    if (!started && cont.isActive) cont.resume(false)
                }
            }
            if (result == true) return true
            if (attempt == 0) delay(250)
        }
        return false
    }

    // ------------------------------------------------------------------
    // Text typing
    // ------------------------------------------------------------------

    suspend fun typeText(text: String): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        // 1) Focused editable node dhoondho
        val target = findEditableNode(rootNode)
        if (target != null) {
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text
                )
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true
            }
            // 2) Clipboard + Paste fallback
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("emi", text))
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun findEditableNode(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // Prefer INPUT_FOCUS, phir ACCESSIBILITY_FOCUS, phir pehla editable node
        try {
            rootNode.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isEditable) return it }
        } catch (_: Exception) {
        }
        try {
            rootNode.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                ?.let { if (it.isEditable) return it }
        } catch (_: Exception) {
        }
        return findFirstEditable(rootNode, depth = 0)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 14) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // ------------------------------------------------------------------
    // Global actions + app open
    // ------------------------------------------------------------------

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** appNameOrPackage: "Chrome", "WhatsApp" ya "com.android.chrome" */
    fun openApp(appNameOrPackage: String): Boolean {
        val query = appNameOrPackage.trim()
        if (query.isBlank()) return false

        // Exact package
        val byPackage = try {
            packageManager.getLaunchIntentForPackage(query)
        } catch (e: Exception) {
            null
        }
        if (byPackage != null) return startAppIntent(byPackage)

        // Naam se search (installed apps ke label mein match)
        val q = query.lowercase()
        val apps = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getInstalledApplications(
                    android.content.pm.PackageManager.ApplicationInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getInstalledApplications(0)
            }
        } catch (e: Exception) {
            return false
        }

        var bestPackage: String? = null
        var bestScore = Int.MAX_VALUE
        for (info in apps) {
            val label = packageManager.getApplicationLabel(info).toString()
            val exact = label.equals(query, ignoreCase = true) ||
                info.packageName.equals(query, ignoreCase = true)
            val contains = label.lowercase().contains(q) ||
                info.packageName.lowercase().contains(q)
            if (exact) {
                bestPackage = info.packageName
                bestScore = 0
                break
            }
            if (contains) {
                val score = min(label.length, 999)
                if (score < bestScore) {
                    bestScore = score
                    bestPackage = info.packageName
                }
            }
        }

        val pkg = bestPackage ?: return false
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return startAppIntent(intent)
    }

    private fun startAppIntent(intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun waitMs(ms: Long) {
        delay(if (ms < 0) 0 else min(ms, 10_000L))
    }

    companion object {
        @Volatile
        var instance: EmiAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
