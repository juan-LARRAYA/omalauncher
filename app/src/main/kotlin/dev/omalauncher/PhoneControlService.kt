package dev.omalauncher

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Lets the agent in Linux use the phone when the user asks: open an app, read what is on screen, tap, type, press
 * back or home, take a picture of the screen. Android only lets an app do this once the user turns the service on in
 * Settings > Accessibility; turning it off there stops everything.
 *
 * It listens on 127.0.0.1 only (Linux shares the phone's loopback) and every request carries the token the service
 * writes into the guest, `~/.config/phone-control/token`. A tap or typing that looks like moving money, deleting
 * something or filling a secret is refused unless the request says `confirm=1`, which the agent sends only after the
 * user said yes in the chat. Each action is logged, without what was typed, to `~/.cache/phone-control.log`.
 */
class PhoneControlService : AccessibilityService() {
    @Volatile private var server: ServerSocket? = null
    private lateinit var token: String

    override fun onServiceConnected() {
        super.onServiceConnected()
        token = loadToken()
        start()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        stop()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    private val guestHome get() = File(filesDir, "arch/root")

    private fun loadToken(): String {
        val file = File(guestHome, ".config/phone-control/token")
        file.parentFile?.mkdirs()
        if (file.isFile) file.readText().trim().takeIf { it.length >= 32 }?.let { return it }
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        file.writeText(fresh + "\n")
        return fresh
    }

    private fun audit(
        what: String,
        detail: String = "",
    ) {
        runCatching {
            val log = File(guestHome, ".cache/phone-control.log")
            log.parentFile?.mkdirs()
            log.appendText("${java.time.Instant.now()} $what $detail\n")
        }
    }

    private fun start() {
        if (server != null) return
        val socket = runCatching { ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1")) }.getOrElse {
            Log.w(TAG, "port $PORT busy", it)
            return
        }
        server = socket
        audit("start", "port $PORT")
        thread(name = "phone-control", isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching { serve(client) }.onFailure { Log.w(TAG, "request failed", it) }
                runCatching { client.close() }
            }
        }
    }

    private fun stop() {
        server?.let { runCatching { it.close() } }
        server = null
        audit("stop")
    }

    private class Reply(
        val status: Int,
        val body: ByteArray,
        val type: String = "text/plain; charset=utf-8",
    ) {
        constructor(status: Int, text: String) : this(status, text.toByteArray())
    }

    private fun serve(client: Socket) {
        client.soTimeout = 5000
        val input = client.getInputStream().bufferedReader()
        val request = PhoneControlRules.parseRequest(input.readLine() ?: return)
        var given: String? = null
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            PhoneControlRules.bearer(line)?.let { given = it }
        }
        val reply =
            when {
                request == null -> Reply(400, "bad request")
                !PhoneControlRules.sameToken(given, token) -> Reply(401, "token")
                else -> runCatching { route(request) }.getOrElse { Reply(500, "error: ${it.javaClass.simpleName}") }
            }
        val head = "HTTP/1.1 ${reply.status} X\r\nContent-Type: ${reply.type}\r\nContent-Length: ${reply.body.size}\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray())
            write(reply.body)
            flush()
        }
    }

    private fun route(r: PhoneRequest): Reply {
        val q = r.query
        val confirmed = q["confirm"] == "1"
        return when (r.path) {
            "/ping" -> Reply(200, "ok")
            "/tree" -> tree()
            "/screenshot" -> screenshot()
            "/open" -> open(q["pkg"])
            "/click" -> click(q["text"], confirmed)
            "/tap" -> tap(q["x"]?.toFloatOrNull(), q["y"]?.toFloatOrNull(), confirmed)
            "/swipe" -> swipe(q["dir"])
            "/type" -> type(q["text"], confirmed)
            "/back" -> global(GLOBAL_ACTION_BACK, "back")
            "/home" -> global(GLOBAL_ACTION_HOME, "home")
            "/recents" -> global(GLOBAL_ACTION_RECENTS, "recents")
            else -> Reply(404, "unknown: ${r.path}")
        }
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        depth: Int = 0,
        visit: (AccessibilityNodeInfo, Int) -> Unit,
    ) {
        visit(node, depth)
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1, visit) }
    }

    private fun label(node: AccessibilityNodeInfo) = listOfNotNull(node.text, node.contentDescription, node.hintText).joinToString(" ")

    private fun subtreeLabel(node: AccessibilityNodeInfo): String {
        val out = StringBuilder()
        walk(node) { n, _ -> if (!n.isPassword) out.append(label(n)).append(' ') }
        return out.toString()
    }

    private fun tree(): Reply {
        val root = rootInActiveWindow ?: return Reply(503, "no active window (locked screen or protected)")
        val out = StringBuilder("package=${root.packageName}\n")
        walk(root) { n, depth ->
            if (out.length > MAX_TREE) return@walk
            val text = if (n.isPassword) "••••" else label(n)
            if (text.isBlank() && !n.isClickable && !n.isEditable) return@walk
            val b = Rect().also { n.getBoundsInScreen(it) }
            val flags = listOfNotNull("click".takeIf { n.isClickable }, "edit".takeIf { n.isEditable }, "pass".takeIf { n.isPassword })
            out.append("  ".repeat(minOf(depth, 12))).append(n.className?.toString()?.substringAfterLast('.')).append(' ')
            out.append('"').append(text.replace('\n', ' ').take(120)).append('"').append(' ')
            out.append(flags.joinToString(",")).append(" [").append(b.left).append(',').append(b.top).append(',')
            out.append(b.right).append(',').append(b.bottom).append("]\n")
        }
        return Reply(200, out.toString())
    }

    private fun open(pkg: String?): Reply {
        if (pkg.isNullOrBlank()) return Reply(400, "pkg")
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return Reply(404, "no such app: $pkg")
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        audit("open", pkg)
        return Reply(200, "opened $pkg")
    }

    private fun click(
        text: String?,
        confirmed: Boolean,
    ): Reply {
        if (text.isNullOrBlank()) return Reply(400, "text")
        val root = rootInActiveWindow ?: return Reply(503, "no active window")
        var exact: AccessibilityNodeInfo? = null
        var partial: AccessibilityNodeInfo? = null
        walk(root) { n, _ ->
            val l = label(n)
            if (l.equals(text, ignoreCase = true)) {
                exact = exact ?: n
            } else if (l.contains(text, ignoreCase = true)) {
                partial = partial ?: n
            }
        }
        var target = exact ?: partial ?: return Reply(404, "not on screen: $text")
        while (!target.isClickable) target = target.parent ?: break
        val shown = subtreeLabel(target) + " " + text
        if (PhoneControlRules.isRisky(shown) && !confirmed) return Reply(409, "needs confirm=1 (asks the user first): $text")
        audit("click", text)
        return if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) Reply(200, "clicked") else Reply(422, "not clickable: $text")
    }

    /** The smallest node under a point, whose label tells what a tap there would press. */
    private fun nodeAt(
        x: Int,
        y: Int,
    ): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        walk(root) { n, _ ->
            val b = Rect().also { n.getBoundsInScreen(it) }
            val area = b.width().toLong() * b.height()
            if (b.contains(x, y) && area in 1 until bestArea) {
                best = n
                bestArea = area
            }
        }
        return best
    }

    private fun dispatch(path: Path, ms: Long): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicReference(false)
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val sent =
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        ok.set(true)
                        latch.countDown()
                    }

                    override fun onCancelled(g: GestureDescription?) = latch.countDown()
                },
                null,
            )
        return sent && latch.await(3, TimeUnit.SECONDS) && ok.get()
    }

    private fun tap(
        x: Float?,
        y: Float?,
        confirmed: Boolean,
    ): Reply {
        if (x == null || y == null) return Reply(400, "x and y")
        val under = nodeAt(x.toInt(), y.toInt())
        val what = under?.let { subtreeLabel(it) }.orEmpty()
        if (PhoneControlRules.isRisky(what) && !confirmed) return Reply(409, "needs confirm=1 (asks the user first): ${what.take(60)}")
        audit("tap", "${x.toInt()},${y.toInt()}")
        return if (dispatch(Path().apply { moveTo(x, y) }, 50)) Reply(200, "tapped") else Reply(422, "tap not done")
    }

    private fun swipe(dir: String?): Reply {
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val path = Path()
        when (dir) {
            "up" -> path.apply { moveTo(w / 2, h * 0.7f); lineTo(w / 2, h * 0.3f) }
            "down" -> path.apply { moveTo(w / 2, h * 0.3f); lineTo(w / 2, h * 0.7f) }
            "left" -> path.apply { moveTo(w * 0.8f, h / 2); lineTo(w * 0.2f, h / 2) }
            "right" -> path.apply { moveTo(w * 0.2f, h / 2); lineTo(w * 0.8f, h / 2) }
            else -> return Reply(400, "dir: up, down, left or right")
        }
        audit("swipe", dir)
        return if (dispatch(path, 300)) Reply(200, "swiped") else Reply(422, "swipe not done")
    }

    private fun type(
        text: String?,
        confirmed: Boolean,
    ): Reply {
        if (text == null) return Reply(400, "text")
        val root = rootInActiveWindow ?: return Reply(503, "no active window")
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return Reply(404, "no focused field")
        if (field.isPassword) return Reply(403, "password field: never typed into")
        if (PhoneControlRules.isSecretField(label(field)) && !confirmed) return Reply(409, "secret field, needs confirm=1")
        val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        audit("type", "${text.length} chars")
        return if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) Reply(200, "typed") else Reply(422, "not typed")
    }

    private fun global(
        action: Int,
        name: String,
    ): Reply {
        audit(name)
        return if (performGlobalAction(action)) Reply(200, name) else Reply(422, "$name not done")
    }

    /** A PNG of the screen; protected windows (banks often are) come out black, and that is Android's rule. */
    private fun screenshot(): Reply = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) screenshotR() else Reply(501, "needs Android 11")

    @RequiresApi(Build.VERSION_CODES.R)
    private fun screenshotR(): Reply {
        val latch = CountDownLatch(1)
        val png = AtomicReference<ByteArray?>(null)
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    runCatching {
                        val buffer = result.hardwareBuffer
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        val soft = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        buffer.close()
                        if (soft != null) png.set(ByteArrayOutputStream().also { soft.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray())
                    }
                    latch.countDown()
                }

                override fun onFailure(errorCode: Int) = latch.countDown()
            },
        )
        latch.await(6, TimeUnit.SECONDS)
        audit("screenshot")
        return png.get()?.let { Reply(200, it, "image/png") } ?: Reply(503, "no screenshot")
    }

    companion object {
        const val PORT = 47831
        private const val TAG = "phone-control"
        private const val MAX_TREE = 200_000
    }
}
