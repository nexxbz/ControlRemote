package com.example.remoto

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityOptions
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.abs

/** PIN de 6 dígitos que protege este teléfono; el otro teléfono debe escribirlo para controlarlo. */
object ReceiverPin {
    private fun prefs(context: Context) = context.getSharedPreferences("ajustes", Context.MODE_PRIVATE)

    fun get(context: Context): String {
        var pin = prefs(context).getString("pin", null)
        if (pin == null) {
            pin = newPin()
            prefs(context).edit().putString("pin", pin).apply()
        }
        return pin
    }

    fun renew(context: Context): String {
        val pin = newPin()
        prefs(context).edit().putString("pin", pin).apply()
        return pin
    }

    private fun newPin(): String = (100000 + SecureRandom().nextInt(900000)).toString()
}

/**
 * Servicio de accesibilidad: abre un puerto por wifi, se anuncia en la red y ejecuta las órdenes
 * (atrás, inicio, volumen, toques, deslizamientos, texto) de quien conozca el PIN.
 */
class RemoteAccessibilityService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private var server: ServerSocket? = null
    private var nsd: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private val clients = CopyOnWriteArrayList<OutputStream>()
    private val pushExec = Executors.newSingleThreadExecutor()
    private var displayListener: DisplayManager.DisplayListener? = null
    private var secondaryOverlayBlocked = false
    private var lastOverlayError = ""
    private var lastOverlayMethod = ""
    private var shizukuOverlayStatus = ""
    private val failedOverlayMethods = mutableMapOf<Int, MutableSet<String>>()
    private val verifyOverlayToken = Any()
    private var manualDisplaySelected = false
    private var lastKnownDisplayCount = 1
    private var cursor: CursorView? = null
    private var cursorLp: WindowManager.LayoutParams? = null
    private var cursorWm: WindowManager? = null
    private var cursorPresentation: Presentation? = null
    private var shizukuOverlayActive = false
    private var activeDisplayId: Int = Display.DEFAULT_DISPLAY
    private var cursorDisplayId: Int = Display.DEFAULT_DISPLAY
    private var cx = 0f
    private var cy = 0f
    private var cursorActive = false
    private var lastPointerMove = 0L
    private var ring: RingView? = null
    private var ringLp: WindowManager.LayoutParams? = null
    private var ringWm: WindowManager? = null
    private var ringPresentation: Presentation? = null
    private var ringDisplayId: Int = Display.DEFAULT_DISPLAY
    private var ringBounds: Rect? = null
    private val hideRing = Runnable { ring?.visibility = View.GONE }
    private class Cand(val node: AccessibilityNodeInfo, val rect: Rect)
    private val hideCursor = Runnable {
        cursor?.visibility = View.GONE
        cursorPresentation?.window?.decorView?.visibility = View.GONE
        if (shizukuOverlayActive) ShizukuBridge.hideOverlayCursor()
        cursorActive = false
    }
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val releaseAwake = Runnable { releaseAwakeLocks() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val m = resources.displayMetrics
        cx = m.widthPixels / 2f
        cy = m.heightPixels / 2f
        ShizukuBridge.tryBindIfPermitted(this)
        registerDisplayListener()
        startServer()
        registerNsd()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        releaseAwakeLocks()
        try {
            displayListener?.let {
                (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.unregisterDisplayListener(it)
            }
        } catch (_: Exception) {
        }
        displayListener = null
        try {
            server?.close()
        } catch (e: Exception) {
        }
        server = null
        try {
            regListener?.let { nsd?.unregisterService(it) }
        } catch (e: Exception) {
        }
        regListener = null
        clients.clear()
        ShizukuBridge.unbind()
        main.removeCallbacksAndMessages(mediaFallbackToken)
        main.removeCallbacksAndMessages(focusRecoverToken)
        main.removeCallbacksAndMessages(verifyOverlayToken)
        main.post {
            removeCursor()
            removeRing()
        }
    }

    private fun registerDisplayListener() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                failedOverlayMethods.remove(displayId)
                shizukuOverlayBlockedUntil.remove(displayId)
                notifyDisplayState()
            }
            override fun onDisplayRemoved(displayId: Int) {
                failedOverlayMethods.remove(displayId)
                shizukuOverlayBlockedUntil.remove(displayId)
                if (ringDisplayId == displayId) {
                    removeRing()
                }
                if (activeDisplayId == displayId) {
                    activeDisplayId = Display.DEFAULT_DISPLAY
                    manualDisplaySelected = false
                    secondaryOverlayBlocked = false
                    lastOverlayError = ""
                    lastOverlayMethod = ""
                    shizukuOverlayStatus = ""
                    removeCursor()
                }
                notifyDisplayState()
            }
            override fun onDisplayChanged(displayId: Int) { notifyDisplayState() }
        }
        displayListener = listener
        try {
            dm.registerDisplayListener(listener, main)
        } catch (_: Exception) {
        }
    }

    private fun buildDisplayStateLine(): String {
        val displays = allDisplays()
        val count = displays.size.coerceAtLeast(1)
        val idx = displays.indexOfFirst { it.displayId == activeDisplayId }.let { if (it >= 0) it else 0 }
        val blocked = if (secondaryOverlayBlocked) 1 else 0
        val note = when {
            secondaryOverlayBlocked && lastOverlayError.isNotEmpty() ->
                lastOverlayError.replace("|", " ").replace("\n", " ").take(100)
            count > 1 && activeDisplayId != Display.DEFAULT_DISPLAY -> {
                val d = displays.getOrNull(idx)
                val sz = d?.let { displaySize(it) }
                val dimText = if (sz != null) "${sz.x}x${sz.y}" else ""
                val methodText = when {
                    shizukuOverlayActive -> shizukuOverlayStatus.ifEmpty { "Shizuku" }
                    lastOverlayMethod.isNotEmpty() -> {
                        val v = cursor
                        val dr = v?.drawCount ?: 0
                        val ad = v?.attachedDisplayId
                        if (ad != null) "$lastOverlayMethod:d$ad:dr$dr" else lastOverlayMethod
                    }
                    else -> ""
                }
                listOf("Puntero en Pantalla ${idx + 1}", methodText, dimText)
                    .filter { it.isNotEmpty() }
                    .joinToString(" · ")
                    .replace("|", " ")
                    .take(100)
            }
            count > 1 -> "En Tel · Toca Pantalla 2 para ver ratón en scrcpy"
            else -> ""
        }
        return "DISPLAYS:$count|$idx|$blocked|$note\n"
    }

    private fun notifyDisplayState() {
        if (clients.isEmpty()) return
        val msg = buildDisplayStateLine().toByteArray(Charsets.UTF_8)
        pushExec.execute {
            for (out in clients) {
                try {
                    out.write(msg)
                    out.flush()
                } catch (_: Exception) {
                    clients.remove(out)
                }
            }
        }
    }

    // ---------- Red ----------

    private fun startServer() {
        if (server != null) return
        Thread {
            try {
                val ss = ServerSocket(CONTROL_PORT)
                server = ss
                while (!ss.isClosed) {
                    val client = ss.accept()
                    Thread { handleClient(client) }.start()
                }
            } catch (e: Exception) {
                server = null
            }
        }.start()
    }

    private fun handleClient(client: Socket) {
        var outRef: OutputStream? = null
        try {
            client.soTimeout = 10000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val out = client.getOutputStream()
            val hello = reader.readLine() ?: return
            if (hello != "HELLO ${ReceiverPin.get(this)}") {
                Thread.sleep(1000)
                out.write("NO\n".toByteArray())
                out.flush()
                return
            }
            out.write("OK ${Build.MODEL}|${Build.VERSION.SDK_INT}|${BuildConfig.VERSION_NAME}\n".toByteArray())
            out.flush()
            outRef = out
            clients.add(out)
            main.post { notifyDisplayState() }
            client.soTimeout = 0
            while (true) {
                val line = reader.readLine() ?: break
                main.post { execute(line) }
            }
        } catch (e: Exception) {
        } finally {
            outRef?.let { clients.remove(it) }
            try {
                client.close()
            } catch (e: Exception) {
            }
        }
    }

    private fun registerNsd() {
        val manager = getSystemService(Context.NSD_SERVICE) as NsdManager
        nsd = manager
        val info = NsdServiceInfo()
        info.serviceName = Build.MODEL
        info.serviceType = SERVICE_TYPE
        info.port = CONTROL_PORT
        val l = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
        }
        regListener = l
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            regListener = null
        }
    }

    // ---------- Órdenes ----------

    private fun execute(line: String) {
        val idx = line.indexOf(':')
        if (idx < 0) return
        val cmd = line.substring(0, idx)
        val arg = line.substring(idx + 1)
        when (cmd) {
            "K" -> key(arg)
            "T" -> typeText(arg)
            "M" -> {
                val p = arg.split(",")
                moveCursor(p.getOrNull(0)?.toIntOrNull() ?: 0, p.getOrNull(1)?.toIntOrNull() ?: 0)
            }
            "C" -> clickAtCursor(arg == "R")
            "S" -> scrollAtCursor(arg.toIntOrNull() ?: 0)
            "D" -> if (arg == "1") dragStart() else dragEnd()
            "DISP" -> selectDisplayByIndex(arg)
            "M_HIDE" -> hideCursorNow()
        }
    }

    private fun key(name: String) {
        when (name) {
            "HOME" -> goHome()
            "BACK" -> goBack()
            "MENU" -> if (!sendPcKey(KeyEvent.KEYCODE_MENU) { performGlobalAction(GLOBAL_ACTION_RECENTS) }) performGlobalAction(GLOBAL_ACTION_RECENTS)
            "SETTINGS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "POWER" -> power()
            "VOL_UP" -> volume(AudioManager.ADJUST_RAISE)
            "VOL_DOWN" -> volume(AudioManager.ADJUST_LOWER)
            "MUTE" -> volume(AudioManager.ADJUST_TOGGLE_MUTE)
            "PLAY" -> playPause(true)
            "PAUSE" -> playPause(false)
            "PLAY_PAUSE" -> togglePlayPause()
            "REWIND" -> media(KeyEvent.KEYCODE_MEDIA_REWIND)
            "FORWARD" -> media(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            "BRIGHT_UP" -> brightness(1)
            "BRIGHT_DOWN" -> brightness(-1)
            "OK" -> {
                if (ring?.visibility == View.VISIBLE && ringDisplayId == activeDisplayId) okPress()
                else if (!sendPcKey(KeyEvent.KEYCODE_DPAD_CENTER) { dpad(4) }) dpad(4)
            }
            "UP" -> arrow(0, KeyEvent.KEYCODE_DPAD_UP)
            "DOWN" -> arrow(1, KeyEvent.KEYCODE_DPAD_DOWN)
            "LEFT" -> arrow(2, KeyEvent.KEYCODE_DPAD_LEFT)
            "RIGHT" -> arrow(3, KeyEvent.KEYCODE_DPAD_RIGHT)
            "STOP" -> media(KeyEvent.KEYCODE_MEDIA_STOP)
            "PREV" -> media(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "NEXT" -> media(KeyEvent.KEYCODE_MEDIA_NEXT)
            "SCREENSHOT" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            "SPACE" -> typeText(" ")
            "BACKSPACE" -> backspace()
            "ENTER" -> if (!sendPcKey(KeyEvent.KEYCODE_ENTER) { enter() }) enter()
            else -> if (name.length == 2 && name[0] == 'N' && name[1].isDigit()) typeText(name.substring(1))
        }
    }

    private fun goBack() {
        val targetId = activeDisplayId
        if (targetId == Display.DEFAULT_DISPLAY) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }
        if (!sendPcKey(KeyEvent.KEYCODE_BACK) { performGlobalAction(GLOBAL_ACTION_BACK) }) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun goHome() {
        val targetId = activeDisplayId
        if (targetId == Display.DEFAULT_DISPLAY) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }
        if (!sendPcKey(KeyEvent.KEYCODE_HOME) { launchHomeOnDisplay(targetId) }) {
            launchHomeOnDisplay(targetId)
        }
    }

    private fun launchHomeOnDisplay(displayId: Int) {
        try {
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            val home = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(home, opts.toBundle())
        } catch (_: Exception) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
    }

    private val focusRecoverToken = Any()

    private fun arrow(dir: Int, keyCode: Int) {
        hideCursorNow()
        main.removeCallbacksAndMessages(focusRecoverToken)
        if (ring?.visibility == View.VISIBLE) {
            if (ringDisplayId == activeDisplayId) {
                moveVirtual(dir, true)
                return
            } else {
                removeRing()
            }
        }
        val targetId = activeDisplayId
        val beforeNode = activeDisplayRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val beforeRect = beforeNode?.let { Rect().apply { it.getBoundsInScreen(this) } }
        if (!sendPcKey(keyCode) {
                main.removeCallbacksAndMessages(focusRecoverToken)
                if (activeDisplayId == targetId) dpad(dir)
            }) {
            dpad(dir)
            return
        }
        main.postAtTime({
            recoverFocusIfStuck(dir, beforeNode, beforeRect)
        }, focusRecoverToken, SystemClock.uptimeMillis() + 160L)
    }

    private fun recoverFocusIfStuck(dir: Int, beforeNode: AccessibilityNodeInfo?, beforeRect: Rect?) {
        val root = activeDisplayRoot() ?: return
        val afterNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val direction = when (dir) {
            0 -> View.FOCUS_UP
            1 -> View.FOCUS_DOWN
            2 -> View.FOCUS_LEFT
            else -> View.FOCUS_RIGHT
        }

        if (afterNode == null) {
            val all = ArrayList<Cand>()
            collect(root, all, 0)
            val focusables = all.filter { it.node.isFocusable && it.node.isVisibleToUser }
            if (focusables.isEmpty()) return
            val selected = focusables.firstOrNull { it.node.isSelected }
            if (selected != null) {
                val next = selected.node.focusSearch(direction)
                if (next != null && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return
                val geom = nearestInDirection(focusables, selected.rect, dir)
                if (geom != null && geom.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return
                if (selected.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return
            }
            val fallback = focusables.minWithOrNull(compareBy<Cand>({ it.rect.top / 40 }, { it.rect.left }))?.node
            fallback?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return
        }

        if (beforeNode == null || beforeRect == null || afterNode.isEditable || afterNode.isScrollable || afterNode.rangeInfo != null) return
        if (afterNode != beforeNode) return
        val afterRect = Rect()
        afterNode.getBoundsInScreen(afterRect)
        if (afterRect != beforeRect) return

        // El evento de teclado no movió el foco desde afterNode: intentamos moverlo al elemento vecino en dir
        val next = afterNode.focusSearch(direction)
        if (next != null && next != afterNode && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            removeRing()
            return
        }

        val all = ArrayList<Cand>()
        collect(root, all, 0)
        val sz = activeDisplaySize()
        val screenArea = sz.x.toFloat() * sz.y
        val small = all.filter { it.rect.width().toFloat() * it.rect.height() < screenArea * 0.7f }
        val focusables = small.filter { it.node.isFocusable && it.node.isVisibleToUser }
        val geom = nearestInDirection(focusables, afterRect, dir)
        if (geom != null && geom.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            removeRing()
            return
        }

        // Si el vecino en dir solo es clicable (no focusable), permitimos seleccionarlo con el recuadro
        val clickables = small.filter { it.node.isClickable && it.node.isVisibleToUser }
        val clickableNeighbor = nearestInDirection(clickables, afterRect, dir)
        if (clickableNeighbor != null) {
            showRing(clickableNeighbor.rect)
        }
    }

    private fun nearestInDirection(list: List<Cand>, from: Rect, dir: Int): Cand? {
        val sx = from.exactCenterX()
        val sy = from.exactCenterY()
        return list
            .filter { it.rect != from }
            .mapNotNull { c ->
                val dx = c.rect.exactCenterX() - sx
                val dy = c.rect.exactCenterY() - sy
                val primary = when (dir) {
                    0 -> -dy
                    1 -> dy
                    2 -> -dx
                    else -> dx
                }
                if (primary <= 4f) null
                else {
                    val perp = if (dir < 2) abs(dx) else abs(dy)
                    c to (primary + 2f * perp)
                }
            }
            .minByOrNull { it.second }
            ?.first
    }

    private fun sendPcKey(keyCode: Int, onFailed: (() -> Unit)? = null): Boolean {
        val targetId = activeDisplayId
        val canUseIme = targetId == Display.DEFAULT_DISPLAY || focusedDisplayId() == targetId
        if (canUseIme && RemoteKeyboardService.isSelected(this)) {
            val ime = RemoteKeyboardService.instance
            if (ime != null && ime.sendPcKey(keyCode)) {
                removeRing()
                return true
            }
        }
        if (ShizukuBridge.sendKey(keyCode, targetId, onFailed)) {
            removeRing()
            return true
        }
        return false
    }

    private fun volume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private val mediaFallbackToken = Any()

    private fun playPause(play: Boolean) {
        main.removeCallbacksAndMessages(mediaFallbackToken)
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val directCode = if (play) KeyEvent.KEYCODE_MEDIA_PLAY else KeyEvent.KEYCODE_MEDIA_PAUSE

        if (!sendPcKey(directCode)) {
            amDispatchMedia(directCode)
        }

        fun scheduleIfNeeded(delayMs: Long, action: () -> Unit) {
            main.postAtTime({
                val playing = am.isMusicActive
                if ((play && !playing) || (!play && playing)) {
                    action()
                }
            }, mediaFallbackToken, SystemClock.uptimeMillis() + delayMs)
        }

        scheduleIfNeeded(250L) { amDispatchMedia(directCode) }
        scheduleIfNeeded(550L) {
            if (!sendPcKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
                amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
        }
        scheduleIfNeeded(900L) { amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }
        scheduleIfNeeded(1250L) {
            val focused = activeDisplayRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused?.isEditable != true) {
                sendPcKey(KeyEvent.KEYCODE_SPACE)
            }
        }
    }

    private fun togglePlayPause() {
        main.removeCallbacksAndMessages(mediaFallbackToken)
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val wasPlaying = am.isMusicActive

        if (!sendPcKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
            amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }

        fun scheduleIfUnchanged(delayMs: Long, action: () -> Unit) {
            main.postAtTime({
                if (am.isMusicActive == wasPlaying) {
                    action()
                }
            }, mediaFallbackToken, SystemClock.uptimeMillis() + delayMs)
        }

        if (wasPlaying) {
            scheduleIfUnchanged(250L) { amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }
            scheduleIfUnchanged(550L) {
                if (!sendPcKey(KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                    amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PAUSE)
                }
            }
            scheduleIfUnchanged(850L) { amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PAUSE) }
            scheduleIfUnchanged(1150L) {
                val focused = activeDisplayRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused?.isEditable != true) {
                    sendPcKey(KeyEvent.KEYCODE_SPACE)
                }
            }
        } else {
            scheduleIfUnchanged(250L) {
                if (!sendPcKey(KeyEvent.KEYCODE_MEDIA_PLAY)) {
                    amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY)
                }
            }
            scheduleIfUnchanged(550L) { amDispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY) }
        }
    }

    private fun media(code: Int) {
        if (sendPcKey(code)) return
        amDispatchMedia(code)
    }

    private fun amDispatchMedia(code: Int) {
        val now = SystemClock.uptimeMillis()
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(
            KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, code, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
        )
        am.dispatchMediaKeyEvent(
            KeyEvent(
                now, now, KeyEvent.ACTION_UP, code, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
        )
    }

    /** Máximo de la escala de brillo de este teléfono (muchos usan 1023, 2047 o 4095 en vez de 255). */
    private fun brightnessMax(): Int {
        return try {
            val res = android.content.res.Resources.getSystem()
            val id = res.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
            if (id != 0) res.getInteger(id).coerceAtLeast(255) else 255
        } catch (e: Exception) {
            255
        }
    }

    /** direction: +1 sube, -1 baja. Cada paso es el 10 % de la escala, así se llega desde 0 hasta el 100 %. */
    private fun brightness(direction: Int) {
        if (!Settings.System.canWrite(this)) return
        val cr = contentResolver
        val max = brightnessMax()
        val current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, max / 2)
        val step = (max * 0.1f).toInt().coerceAtLeast(1)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (current + direction * step).coerceIn(1, max))
    }

    /**
     * Cruceta real. En Android 13+ el sistema ejecuta las teclas de dirección y OK como un control de TV
     * (mueve el foco en cualquier app). En versiones anteriores se mueve el foco desde accesibilidad.
     * dir: 0 arriba, 1 abajo, 2 izquierda, 3 derecha, 4 centro (OK).
     */
    private fun dpad(dir: Int) {
        if (Build.VERSION.SDK_INT >= 33 && activeDisplayId == Display.DEFAULT_DISPLAY) {
            val action = when (dir) {
                0 -> GLOBAL_ACTION_DPAD_UP
                1 -> GLOBAL_ACTION_DPAD_DOWN
                2 -> GLOBAL_ACTION_DPAD_LEFT
                3 -> GLOBAL_ACTION_DPAD_RIGHT
                else -> GLOBAL_ACTION_DPAD_CENTER
            }
            if (performGlobalAction(action)) return
        }
        if (dir == 4) okPress() else if (!moveNative(dir)) moveVirtual(dir, true)
    }

    // ---------- Cruceta por pantalla (Android 12 o menor, o si el sistema no la ejecuta) ----------
    // Se dibuja un recuadro sobre el elemento seleccionado; las flechas lo mueven al elemento más cercano
    // en esa dirección y OK lo pulsa. Funciona aunque la app no soporte navegación con teclado.

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<Cand>, depth: Int) {
        if (node == null || depth > 40 || out.size > 500) return
        if (!node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        if ((node.isClickable || node.isFocusable) && node.isEnabled && r.width() > 8 && r.height() > 8) {
            out.add(Cand(node, r))
        }
        for (i in 0 until node.childCount) collect(node.getChild(i), out, depth + 1)
    }

    /**
     * Si la app ya tiene un elemento con foco (como las apps de TV), se usa la navegación nativa del sistema:
     * el foco se mueve con el mismo buscador de foco que usan las flechas de un teclado y la app dibuja su
     * propio resaltado. Devuelve false si no hay foco y entonces se usa el recuadro.
     */
    private fun moveNative(dir: Int): Boolean {
        val root = activeDisplayRoot() ?: return false
        val current = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val direction = when (dir) {
            0 -> View.FOCUS_UP
            1 -> View.FOCUS_DOWN
            2 -> View.FOCUS_LEFT
            else -> View.FOCUS_RIGHT
        }
        val next = current.focusSearch(direction)
        if (next != null && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            removeRing()
            return true
        }
        // Borde de la lista: se desplaza como lo haría la app
        val r = Rect()
        current.getBoundsInScreen(r)
        return scrollForDirection(root, r, dir)
    }

    private fun moveVirtual(dir: Int, retry: Boolean) {
        val root = activeDisplayRoot() ?: return
        val all = ArrayList<Cand>()
        collect(root, all, 0)
        val sz = activeDisplaySize()
        val screenArea = sz.x.toFloat() * sz.y
        var list: List<Cand> = all.filter { it.rect.width().toFloat() * it.rect.height() < screenArea * 0.7f }
        val focusables = list.filter { it.node.isFocusable }
        val ringOnNonFocusable = ringBounds != null && list.any { it.rect == ringBounds } && focusables.none { it.rect == ringBounds }
        if (focusables.size >= 2 && !ringOnNonFocusable) list = focusables
        if (list.isEmpty()) return

        var cur: Rect? = ringBounds?.let { r -> list.firstOrNull { it.rect == r }?.rect }
        if (cur == null) {
            val f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null) {
                val fr = Rect()
                f.getBoundsInScreen(fr)
                if (list.any { it.rect == fr }) cur = fr
            }
        }
        if (cur == null) {
            // Primera pulsación: se marca el elemento más arriba y a la izquierda
            val first = list.minWithOrNull(compareBy<Cand>({ it.rect.top / 40 }, { it.rect.left }))
            if (first != null) showRing(first.rect)
            return
        }

        val cx = cur.exactCenterX()
        val cy = cur.exactCenterY()
        var best: Cand? = null
        var bestScore = Float.MAX_VALUE
        for (c in list) {
            if (c.rect == cur) continue
            val dx = c.rect.exactCenterX() - cx
            val dy = c.rect.exactCenterY() - cy
            val primary = when (dir) {
                0 -> -dy
                1 -> dy
                2 -> -dx
                else -> dx
            }
            if (primary <= 4f) continue
            val perp = if (dir < 2) abs(dx) else abs(dy)
            val score = primary + 2f * perp
            if (score < bestScore) {
                bestScore = score
                best = c
            }
        }
        val target = best
        if (target != null) {
            if (RemoteKeyboardService.isSelected(this) && target.node.isFocusable &&
                target.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            ) {
                removeRing()
                return
            }
            showRing(target.rect)
            return
        }
        // No hay más elementos en esa dirección: se desplaza la lista y se vuelve a intentar una vez
        if (retry && scrollForDirection(root, cur, dir)) {
            main.postDelayed({ moveVirtual(dir, false) }, 450)
        }
    }

    private fun scrollForDirection(root: AccessibilityNodeInfo, cur: Rect, dir: Int): Boolean {
        val action = when (dir) {
            0 -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
            1 -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            2 -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
            else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
        }
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.isVisibleToUser && n.isScrollable) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.contains(cur.centerX(), cur.centerY())) {
                    val area = r.width().toLong() * r.height()
                    if (area < bestArea) {
                        bestArea = area
                        best = n
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return best?.performAction(action) ?: false
    }

    /** OK: pulsa el elemento marcado; si no se puede, toca en su centro. */
    private fun okPress() {
        val r = ringBounds
        if (r != null && ring?.visibility == View.VISIBLE && ringDisplayId == activeDisplayId) {
            val root = activeDisplayRoot()
            if (root != null) {
                val all = ArrayList<Cand>()
                collect(root, all, 0)
                val match = all.firstOrNull { it.rect == r }
                var n: AccessibilityNodeInfo? = match?.node
                while (n != null) {
                    if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                    n = n.parent
                }
            }
            val path = Path()
            path.moveTo(r.exactCenterX(), r.exactCenterY())
            gesture(path, 60)
            return
        }
        // Sin recuadro: se usa el elemento con foco
        val root = activeDisplayRoot()
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        if (focused != null) {
            if (focused.isEditable) {
                enter()
                return
            }
            var n: AccessibilityNodeInfo? = focused
            while (n != null) {
                if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                n = n.parent
            }
            // No es "clicable" (apps de TV con su propia tecla OK): se toca en su centro
            val bounds = Rect()
            focused.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0) {
                val path = Path()
                path.moveTo(bounds.exactCenterX(), bounds.exactCenterY())
                gesture(path, 60)
                return
            }
        }
        // Sin foco: solo si el puntero sigue activo se hace clic donde está
        if (cursorActive && System.currentTimeMillis() - lastPointerMove < 60000L) clickAtCursor(false)
    }

    private fun showRing(r: Rect) {
        val targetDisplay = activeDisplay()
        val targetId = targetDisplay?.displayId ?: Display.DEFAULT_DISPLAY
        if (targetId != ringDisplayId) {
            removeRing()
        }
        ringBounds = r
        val existing = ring
        val lp = ringLp
        if (existing == null || lp == null) {
            if (targetId == Display.DEFAULT_DISPLAY || targetDisplay == null) {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val view = RingView(this)
                val params = WindowManager.LayoutParams(
                    r.width(), r.height(),
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = r.left
                    y = r.top
                }
                try {
                    wm.addView(view, params)
                    ring = view
                    ringLp = params
                    ringWm = wm
                    ringPresentation = null
                    ringDisplayId = targetId
                } catch (e: Exception) {
                    return
                }
            } else {
                var added = false
                for ((wm, ctx, type, _) in buildOverlayCandidates(targetDisplay)) {
                    val view = RingView(ctx)
                    val params = WindowManager.LayoutParams(
                        r.width(), r.height(),
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = r.left
                        y = r.top
                    }
                    try {
                        wm.addView(view, params)
                        ring = view
                        ringLp = params
                        ringWm = wm
                        ringPresentation = null
                        ringDisplayId = targetId
                        added = true
                        break
                    } catch (_: Exception) {
                    }
                }
                if (!added) {
                    val presTypes = listOf(
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        null
                    )
                    for (pType in presTypes) {
                        try {
                            val base = if (pType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) this else (applicationContext ?: this)
                            val pres = object : Presentation(base, targetDisplay, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {}
                            val view = RingView(pres.context)
                            val win = pres.window
                            if (win != null) {
                                if (pType != null) win.setType(pType)
                                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                                win.addFlags(
                                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                                )
                                win.setGravity(Gravity.TOP or Gravity.START)
                            }
                            pres.setContentView(view)
                            pres.show()
                            if (win != null) {
                                win.setLayout(r.width(), r.height())
                                win.attributes = win.attributes.apply {
                                    x = r.left
                                    y = r.top
                                }
                            }
                            ring = view
                            ringLp = win?.attributes
                            ringWm = null
                            ringPresentation = pres
                            ringDisplayId = targetId
                            added = true
                            break
                        } catch (_: Exception) {
                        }
                    }
                }
                if (!added) return
            }
        } else {
            lp.width = r.width()
            lp.height = r.height()
            lp.x = r.left
            lp.y = r.top
            try {
                val pres = ringPresentation
                if (pres != null) {
                    pres.window?.setLayout(r.width(), r.height())
                    pres.window?.attributes = lp
                } else {
                    (ringWm ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager)).updateViewLayout(existing, lp)
                }
            } catch (e: Exception) {
            }
        }
        ring?.visibility = View.VISIBLE
        ringPresentation?.window?.decorView?.visibility = View.VISIBLE
        ring?.invalidate()
        main.removeCallbacks(hideRing)
        main.postDelayed(hideRing, 10000)
    }

    private fun removeRing() {
        val pres = ringPresentation
        ringPresentation = null
        val view = ring
        ring = null
        ringLp = null
        val wm = ringWm ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
        ringWm = null
        ringDisplayId = Display.DEFAULT_DISPLAY
        ringBounds = null
        if (pres != null) {
            try {
                pres.dismiss()
            } catch (_: Exception) {
            }
        } else if (view != null) {
            try {
                wm.removeView(view)
            } catch (_: Exception) {
            }
        }
    }

    // ---------- Encender / apagar ----------

    /** Un solo botón: si la pantalla está encendida la apaga; si está apagada la enciende. */
    private fun power() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isInteractive) {
            holdAwakeForWake()
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            wakeScreen()
        }
    }

    /** Con la pantalla apagada se mantiene la conexión viva un rato para poder volver a encenderla. */
    @Suppress("DEPRECATION")
    private fun holdAwakeForWake() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (cpuLock == null) cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "controlremoto:cpu")
            cpuLock?.acquire(30 * 60 * 1000L)
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "controlremoto:wifi")
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
            main.removeCallbacks(releaseAwake)
            main.postDelayed(releaseAwake, 30 * 60 * 1000L)
        } catch (e: Exception) {
        }
    }

    private fun releaseAwakeLocks() {
        try {
            if (cpuLock?.isHeld == true) cpuLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "controlremoto:wake"
            )
            wl.acquire(5000)
        } catch (e: Exception) {
        }
        main.removeCallbacks(releaseAwake)
        releaseAwakeLocks()
    }

    private fun backspace() {
        val node = activeDisplayRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        val current = if (node.isShowingHintText) "" else (node.text?.toString() ?: "")
        if (current.isEmpty()) return
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, current.dropLast(1))
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun enter() {
        val node = activeDisplayRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val ok = node?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false
        if (!ok) dpad(4)
    }

    private fun typeText(text: String) {
        val node = activeDisplayRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        val current = if (node.isShowingHintText) "" else (node.text?.toString() ?: "")
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, current + text)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // ---------- Gestos y cursor (multipantalla para scrcpy --new-display) ----------

    private fun allDisplays(): List<Display> {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return emptyList()
        val byId = LinkedHashMap<Int, Display>()
        for (d in dm.displays) {
            if (d.isValid) byId[d.displayId] = d
        }
        for (d in dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (d.isValid) byId[d.displayId] = d
        }
        try {
            for (d in dm.getDisplays("android.hardware.display.category.ALL_INCLUDING_DISABLED")) {
                if (d.isValid && d.state != Display.STATE_OFF) byId[d.displayId] = d
            }
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val map = windowsOnAllDisplays
                for (i in 0 until map.size()) {
                    val d = dm.getDisplay(map.keyAt(i))
                    if (d != null && d.isValid) byId[d.displayId] = d
                }
            } catch (_: Exception) {
            }
        }
        return byId.values.sortedBy { it.displayId }
    }

    private fun displaySize(display: Display): Point {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val wm = createDisplayContext(display).getSystemService(WindowManager::class.java)
                if (wm != null) {
                    val b = wm.currentWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) return Point(b.width(), b.height())
                }
            } catch (_: Exception) {
            }
        }
        val p = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(p)
        if (p.x <= 0 || p.y <= 0) {
            val m = resources.displayMetrics
            return Point(m.widthPixels.coerceAtLeast(1), m.heightPixels.coerceAtLeast(1))
        }
        return p
    }

    private fun activeDisplay(): Display? {
        val displays = allDisplays()
        return displays.firstOrNull { it.displayId == activeDisplayId }
            ?: displays.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY }
            ?: displays.firstOrNull()
    }

    private fun activeDisplaySize(): Point {
        val d = activeDisplay() ?: return resources.displayMetrics.let { Point(it.widthPixels, it.heightPixels) }
        if (d.displayId != activeDisplayId) activeDisplayId = d.displayId
        return displaySize(d)
    }

    private fun focusedDisplayId(): Int? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val map = windowsOnAllDisplays
            for (i in 0 until map.size()) {
                val dId = map.keyAt(i)
                if (map.valueAt(i).any { it.isFocused }) return dId
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun activeDisplayRoot(): AccessibilityNodeInfo? {
        if (activeDisplayId == Display.DEFAULT_DISPLAY) return rootInActiveWindow
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val list = windowsOnAllDisplays.get(activeDisplayId)
                if (!list.isNullOrEmpty()) {
                    val appWins = list.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    val candidates = appWins.ifEmpty { list }
                    for (w in candidates) {
                        if (w.isFocused) w.root?.let { return it }
                    }
                    for (w in candidates) {
                        if (w.isActive) w.root?.let { return it }
                    }
                    for (w in candidates.sortedByDescending { it.layer }) {
                        w.root?.let { return it }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return if (focusedDisplayId() == activeDisplayId) rootInActiveWindow else null
    }

    private fun useKernelUhid(displayId: Int = activeDisplayId): Boolean =
        displayId == Display.DEFAULT_DISPLAY && ShizukuBridge.isUhidReady()

    private fun hideOverlayKeepActive() {
        main.removeCallbacks(hideCursor)
        cursor?.visibility = View.GONE
        cursorPresentation?.window?.decorView?.visibility = View.GONE
        if (shizukuOverlayActive) {
            shizukuOverlayActive = false
            ShizukuBridge.hideOverlayCursor()
        }
        cursorActive = true
        if (secondaryOverlayBlocked) {
            secondaryOverlayBlocked = false
            notifyDisplayState()
        }
    }

    private fun switchActiveDisplay(target: Display, recenter: Boolean) {
        activeDisplayId = target.displayId
        if (recenter) {
            val p = displaySize(target)
            cx = p.x / 2f
            cy = p.y / 2f
        }
    }

    private val shizukuOverlayBlockedUntil = mutableMapOf<Int, Long>()

    private fun selectDisplayByIndex(arg: String) {
        val parts = arg.split(":")
        val index = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val revealCursor = parts.getOrNull(1) != "0"
        val displays = allDisplays()
        if (displays.isEmpty()) return
        val target = displays[index.coerceIn(0, displays.lastIndex)]
        manualDisplaySelected = true
        failedOverlayMethods.remove(target.displayId)
        shizukuOverlayBlockedUntil.remove(target.displayId)
        if (ringDisplayId != target.displayId) removeRing()
        switchActiveDisplay(target, recenter = target.displayId != activeDisplayId)
        lastPointerMove = System.currentTimeMillis()
        if (!revealCursor) {
            hideCursorNow()
        } else if (useKernelUhid(target.displayId)) {
            hideOverlayKeepActive()
        } else {
            showCursor()
        }
        notifyDisplayState()
    }

    private data class OverlayCandidate(
        val wm: WindowManager,
        val ctx: Context,
        val type: Int,
        val tag: String
    )

    private fun buildOverlayCandidates(display: Display): List<OverlayCandidate> {
        val attempts = mutableListOf<OverlayCandidate>()
        if (display.displayId == Display.DEFAULT_DISPLAY) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            attempts.add(OverlayCandidate(wm, this, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, "A11y"))
            return attempts
        }
        val appCtx = applicationContext ?: this
        val a11yType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        val appType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        // 1. TYPE_ACCESSIBILITY_OVERLAY primero (no requiere SYSTEM_ALERT_WINDOW y tiene capa más alta)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                val winCtx = createWindowContext(display, a11yType, null)
                winCtx.getSystemService(WindowManager::class.java)?.let { wm ->
                    attempts.add(OverlayCandidate(wm, winCtx, a11yType, "A11yWin"))
                }
            } catch (_: Exception) {
            }
        }
        try {
            val dCtx = createDisplayContext(display)
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    val winCtx = dCtx.createWindowContext(a11yType, null)
                    winCtx.getSystemService(WindowManager::class.java)?.let { wm ->
                        attempts.add(OverlayCandidate(wm, winCtx, a11yType, "A11yDispWin"))
                    }
                } catch (_: Exception) {
                }
            }
            dCtx.getSystemService(WindowManager::class.java)?.let { wm ->
                attempts.add(OverlayCandidate(wm, dCtx, a11yType, "A11yDisp"))
            }
        } catch (_: Exception) {
        }

        // 2. TYPE_APPLICATION_OVERLAY con el contexto del servicio y de la app
        if (Build.VERSION.SDK_INT >= 31) {
            for ((baseTag, base) in listOf("AppWin" to this, "AppWinCtx" to appCtx)) {
                try {
                    val winCtx = base.createWindowContext(display, appType, null)
                    winCtx.getSystemService(WindowManager::class.java)?.let { wm ->
                        attempts.add(OverlayCandidate(wm, winCtx, appType, baseTag))
                    }
                } catch (_: Exception) {
                }
            }
        }
        for ((dTag, base) in listOf("AppDisp" to appCtx, "AppSvcDisp" to this)) {
            try {
                val displayCtx = base.createDisplayContext(display)
                if (Build.VERSION.SDK_INT >= 30) {
                    try {
                        val winCtx = displayCtx.createWindowContext(appType, null)
                        winCtx.getSystemService(WindowManager::class.java)?.let { wm ->
                            attempts.add(OverlayCandidate(wm, winCtx, appType, "${dTag}Win"))
                        }
                    } catch (_: Exception) {
                    }
                }
                displayCtx.getSystemService(WindowManager::class.java)?.let { wm ->
                    attempts.add(OverlayCandidate(wm, displayCtx, appType, dTag))
                }
            } catch (_: Exception) {
            }
        }
        return attempts
    }

    private fun scheduleVerifyOverlay(targetDisplayId: Int, tag: String) {
        if (targetDisplayId == Display.DEFAULT_DISPLAY) return
        main.removeCallbacksAndMessages(verifyOverlayToken)
        main.postAtTime({
            if (activeDisplayId != targetDisplayId || shizukuOverlayActive) return@postAtTime
            val v = cursor ?: return@postAtTime
            val att = v.attachedDisplayId
            val dr = v.drawCount
            if ((att != null && att != targetDisplayId) || dr == 0) {
                failedOverlayMethods.getOrPut(targetDisplayId) { mutableSetOf() }.add(tag)
                lastOverlayError = if (att != null && att != targetDisplayId) {
                    "$tag:wrongDisp($att!=$targetDisplayId)"
                } else {
                    "$tag:noDraw(att=$att)"
                }
                removeCursor()
                showCursor()
            } else {
                notifyDisplayState()
            }
        }, verifyOverlayToken, SystemClock.uptimeMillis() + 240L)
    }

    private fun tryAddCursorView(display: Display, x: Int, y: Int): Boolean {
        val sz = displaySize(display)
        val posX = (x + 2).coerceIn(0, (sz.x - 4).coerceAtLeast(0))
        val posY = (y + 2).coerceIn(0, (sz.y - 4).coerceAtLeast(0))
        val failed = failedOverlayMethods[display.displayId].orEmpty()
        val attempts = buildOverlayCandidates(display)

        var lastErr = lastOverlayError
        for ((wm, ctx, type, tag) in attempts) {
            if (tag in failed) continue
            val view = CursorView(ctx, sz)
            val params = WindowManager.LayoutParams(
                view.prefW, view.prefH,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            params.x = posX
            params.y = posY
            try {
                wm.addView(view, params)
                cursor = view
                cursorLp = params
                cursorWm = wm
                cursorPresentation = null
                cursorDisplayId = display.displayId
                lastOverlayMethod = tag
                lastOverlayError = ""
                scheduleVerifyOverlay(display.displayId, tag)
                return true
            } catch (e: Exception) {
                lastErr = "$tag:${e.javaClass.simpleName}:${e.message ?: ""}"
            }
        }

        if (display.displayId != Display.DEFAULT_DISPLAY) {
            val presTypes = listOf(
                "PresA11y" to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                "PresApp" to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                "PresDef" to null
            )
            for ((tag, pType) in presTypes) {
                if (tag in failed) continue
                try {
                    val base = if (pType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) this else (applicationContext ?: this)
                    val pres = object : Presentation(base, display, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {}
                    val view = CursorView(pres.context, sz)
                    val win = pres.window
                    if (win != null) {
                        if (pType != null) win.setType(pType)
                        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                        win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                        win.addFlags(
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        )
                        win.setGravity(Gravity.TOP or Gravity.START)
                    }
                    pres.setContentView(view)
                    pres.show()
                    if (win != null) {
                        win.setLayout(view.prefW, view.prefH)
                        win.attributes = win.attributes.apply {
                            this.x = posX
                            this.y = posY
                        }
                    }
                    cursorLp = win?.attributes
                    cursor = view
                    cursorWm = null
                    cursorPresentation = pres
                    cursorDisplayId = display.displayId
                    lastOverlayMethod = tag
                    lastOverlayError = ""
                    scheduleVerifyOverlay(display.displayId, tag)
                    return true
                } catch (e: Exception) {
                    lastErr = "$tag:${e.javaClass.simpleName}:${e.message ?: ""}"
                }
            }
        }

        lastOverlayError = lastErr
        lastOverlayMethod = ""
        return false
    }

    private fun gesture(path: Path, duration: Long, displayId: Int = activeDisplayId) {
        val b = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
        if (Build.VERSION.SDK_INT >= 30) {
            b.setDisplayId(displayId)
        }
        dispatchGesture(b.build(), null, null)
    }

    private fun swipe(fx1: Float, fy1: Float, fx2: Float, fy2: Float) {
        val s = activeDisplaySize()
        val path = Path()
        path.moveTo(fx1 * s.x, fy1 * s.y)
        path.lineTo(fx2 * s.x, fy2 * s.y)
        gesture(path, 250)
    }

    private fun moveCursor(dx: Int, dy: Int) {
        val displays = allDisplays()
        var displayChanged = displays.size != lastKnownDisplayCount
        lastKnownDisplayCount = displays.size
        if (!cursorActive && displays.isNotEmpty()) {
            val activeList = displays.filter { it.state != Display.STATE_OFF }.ifEmpty { displays }
            val keepCurrent = manualDisplaySelected && displays.any { it.displayId == activeDisplayId }
            if (!keepCurrent) {
                val targetId = focusedDisplayId()?.takeIf { id -> displays.any { it.displayId == id } }
                    ?: activeList.firstOrNull { it.displayId == activeDisplayId }?.displayId
                    ?: activeList[0].displayId
                if (targetId != activeDisplayId) {
                    val target = displays.first { it.displayId == targetId }
                    switchActiveDisplay(target, recenter = true)
                    displayChanged = true
                }
            }
        } else if (displays.isNotEmpty() && displays.none { it.displayId == activeDisplayId }) {
            manualDisplaySelected = false
            switchActiveDisplay(displays[0], recenter = true)
            displayChanged = true
        }

        val size = activeDisplaySize()
        val nx = cx + dx
        val ny = cy + dy
        val anyDragging = uhidDragging || dragStroke != null

        if (!anyDragging && displays.size > 1) {
            val idx = displays.indexOfFirst { it.displayId == activeDisplayId }
            if (idx >= 0) {
                if (nx > size.x.toFloat() && dx > 0 && idx + 1 < displays.size) {
                    val next = displays[idx + 1]
                    val nextSize = displaySize(next)
                    val yRatio = (ny / size.y.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                    manualDisplaySelected = true
                    switchActiveDisplay(next, recenter = false)
                    cx = (nx - size.x.toFloat()).coerceIn(0f, nextSize.x.toFloat())
                    cy = (yRatio * nextSize.y.toFloat()).coerceIn(0f, nextSize.y.toFloat())
                    lastPointerMove = System.currentTimeMillis()
                    if (useKernelUhid(next.displayId)) {
                        hideOverlayKeepActive()
                    } else {
                        showCursor()
                    }
                    notifyDisplayState()
                    return
                } else if (nx < 0f && dx < 0 && idx - 1 >= 0) {
                    val prev = displays[idx - 1]
                    val prevSize = displaySize(prev)
                    val yRatio = (ny / size.y.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                    manualDisplaySelected = true
                    switchActiveDisplay(prev, recenter = false)
                    cx = (prevSize.x.toFloat() + nx).coerceIn(0f, prevSize.x.toFloat())
                    cy = (yRatio * prevSize.y.toFloat()).coerceIn(0f, prevSize.y.toFloat())
                    lastPointerMove = System.currentTimeMillis()
                    if (useKernelUhid(prev.displayId)) {
                        hideOverlayKeepActive()
                    } else {
                        showCursor()
                    }
                    notifyDisplayState()
                    return
                }
            }
        }

        cx = nx.coerceIn(0f, size.x.toFloat())
        cy = ny.coerceIn(0f, size.y.toFloat())
        lastPointerMove = System.currentTimeMillis()

        if (useKernelUhid(activeDisplayId)) {
            hideOverlayKeepActive()
            ShizukuBridge.moveUhid(dx, dy)
            if (displayChanged) notifyDisplayState()
            return
        }

        showCursor()
        if (displayChanged) notifyDisplayState()
        if (dragStroke != null) {
            dragPump()
        }
    }

    // ---------- Apretar y deslizar (arrastrar) ----------
    // Se mantiene el dedo "apretado" en el cursor con un gesto continuo y se va moviendo con el panel táctil.

    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragBusy = false
    private var dragEndRequested = false
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragDisplayId = Display.DEFAULT_DISPLAY
    private var uhidDragging = false

    private fun dragStart() {
        if (useKernelUhid(activeDisplayId)) {
            uhidDragging = true
            dragDisplayId = activeDisplayId
            ShizukuBridge.drag(activeDisplayId, cx, cy, 0)
            return
        }
        if (dragStroke != null) return
        dragLastX = cx
        dragLastY = cy
        dragDisplayId = activeDisplayId
        dragEndRequested = false
        val path = Path()
        path.moveTo(cx, cy)
        val stroke = GestureDescription.StrokeDescription(path, 0L, 1L, true)
        dragStroke = stroke
        dragBusy = true
        val b = GestureDescription.Builder().addStroke(stroke)
        if (Build.VERSION.SDK_INT >= 30) b.setDisplayId(dragDisplayId)
        val ok = dispatchGesture(
            b.build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    main.post { dragBusy = false; dragPump() }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    main.post { dragBusy = false; dragStroke = null }
                }
            },
            null
        )
        if (!ok) {
            dragBusy = false
            dragStroke = null
        }
        showCursor()
    }

    private fun dragEnd() {
        if (uhidDragging) {
            uhidDragging = false
            ShizukuBridge.drag(dragDisplayId, cx, cy, 2)
            return
        }
        if (dragStroke == null) return
        dragEndRequested = true
        dragPump()
    }

    private fun dragPump() {
        val stroke = dragStroke ?: return
        if (dragBusy) return
        val end = dragEndRequested
        if (!end && cx == dragLastX && cy == dragLastY) return
        val path = Path()
        path.moveTo(dragLastX, dragLastY)
        path.lineTo(cx, cy)
        val next = stroke.continueStroke(path, 0L, if (end) 50L else 20L, !end)
        dragLastX = cx
        dragLastY = cy
        if (end) {
            dragStroke = null
            dragEndRequested = false
        } else {
            dragStroke = next
        }
        dragBusy = true
        val b = GestureDescription.Builder().addStroke(next)
        if (Build.VERSION.SDK_INT >= 30) b.setDisplayId(dragDisplayId)
        val ok = dispatchGesture(
            b.build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    main.post { dragBusy = false; dragPump() }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    main.post { dragBusy = false; dragStroke = null; dragEndRequested = false }
                }
            },
            null
        )
        if (!ok) {
            dragBusy = false
            dragStroke = null
            dragEndRequested = false
        }
    }

    private fun clickAtCursor(hold: Boolean) {
        if (useKernelUhid(activeDisplayId)) {
            ShizukuBridge.click(activeDisplayId, cx, cy, hold)
            return
        }
        val path = Path()
        path.moveTo(cx, cy)
        gesture(path, if (hold) 700L else 60L)
        showCursor()
    }

    private fun scrollAtCursor(amount: Int) {
        if (amount == 0) return
        if (useKernelUhid(activeDisplayId)) {
            ShizukuBridge.scroll(activeDisplayId, cx, cy, amount.toFloat())
            return
        }
        val s = activeDisplaySize()
        val dist = 150f * amount
        val y2 = (cy + dist).coerceIn(0f, s.y.toFloat())
        val path = Path()
        path.moveTo(cx, cy)
        path.lineTo(cx, y2)
        gesture(path, 250)
        showCursor()
    }

    private fun showCursor() {
        val display = activeDisplay()
        val targetDisplayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        if (targetDisplayId != cursorDisplayId) {
            removeCursor()
        }
        val x = cx.toInt()
        val y = cy.toInt()
        val sz = if (display != null) displaySize(display) else activeDisplaySize()
        val posX = (x + 2).coerceIn(0, (sz.x - 4).coerceAtLeast(0))
        val posY = (y + 2).coerceIn(0, (sz.y - 4).coerceAtLeast(0))

        if (shizukuOverlayActive && targetDisplayId != Display.DEFAULT_DISPLAY) {
            ShizukuBridge.showOverlayCursor(targetDisplayId, posX, posY) { ok, st ->
                if (!ok) {
                    shizukuOverlayActive = false
                    secondaryOverlayBlocked = true
                    if (st.isNotEmpty()) lastOverlayError = st
                    notifyDisplayState()
                } else if (st.isNotEmpty() && st != shizukuOverlayStatus) {
                    shizukuOverlayStatus = st
                    notifyDisplayState()
                }
            }
            cursorActive = true
            main.removeCallbacks(hideCursor)
            main.postDelayed(hideCursor, 15000)
            return
        }

        val existing = cursor
        val lp = cursorLp
        if (existing == null || lp == null) {
            val added = if (display != null) {
                tryAddCursorView(display, x, y)
            } else {
                false
            }
            val blockedUntil = shizukuOverlayBlockedUntil[targetDisplayId] ?: 0L
            if (!added && targetDisplayId != Display.DEFAULT_DISPLAY && ShizukuBridge.isReady() && SystemClock.uptimeMillis() >= blockedUntil) {
                shizukuOverlayActive = true
                cursorDisplayId = targetDisplayId
                secondaryOverlayBlocked = true
                ShizukuBridge.showOverlayCursor(targetDisplayId, posX, posY) { ok, st ->
                    shizukuOverlayActive = ok
                    if (ok && activeDisplayId == targetDisplayId) {
                        secondaryOverlayBlocked = false
                        shizukuOverlayStatus = st.ifEmpty { "Shizuku" }
                        lastOverlayError = ""
                        notifyDisplayState()
                        main.postDelayed({
                            if (shizukuOverlayActive && activeDisplayId == targetDisplayId) {
                                ShizukuBridge.getOverlayStatusAsync { latest ->
                                    if (latest.startsWith("ERR:") || latest.contains(":dr=0")) {
                                        ShizukuBridge.showOverlayCursor(targetDisplayId, cx.toInt() + 2, cy.toInt() + 2) { ok2, st2 ->
                                            shizukuOverlayActive = ok2
                                            if (ok2) {
                                                shizukuOverlayStatus = st2.ifEmpty { "Shizuku" }
                                            } else {
                                                shizukuOverlayBlockedUntil[targetDisplayId] = SystemClock.uptimeMillis() + 3000L
                                                secondaryOverlayBlocked = true
                                                if (st2.isNotEmpty()) lastOverlayError = st2
                                            }
                                            notifyDisplayState()
                                        }
                                    } else if (latest.isNotEmpty() && latest != shizukuOverlayStatus) {
                                        shizukuOverlayStatus = latest
                                        notifyDisplayState()
                                    }
                                }
                            }
                        }, 260L)
                    } else if (!ok) {
                        shizukuOverlayBlockedUntil[targetDisplayId] = SystemClock.uptimeMillis() + 3000L
                        secondaryOverlayBlocked = true
                        if (st.isNotEmpty()) lastOverlayError = st
                        notifyDisplayState()
                    }
                }
            } else {
                val wasBlocked = secondaryOverlayBlocked
                secondaryOverlayBlocked = targetDisplayId != Display.DEFAULT_DISPLAY && !added
                if (wasBlocked != secondaryOverlayBlocked || secondaryOverlayBlocked) {
                    notifyDisplayState()
                }
            }
        } else {
            lp.x = posX
            lp.y = posY
            existing.visibility = View.VISIBLE
            cursorPresentation?.window?.decorView?.visibility = View.VISIBLE
            try {
                val pres = cursorPresentation
                if (pres != null) {
                    pres.window?.attributes = lp
                } else {
                    cursorWm?.updateViewLayout(existing, lp)
                }
                existing.invalidate()
            } catch (_: Exception) {
                removeCursor()
            }
            if (secondaryOverlayBlocked && targetDisplayId == Display.DEFAULT_DISPLAY) {
                secondaryOverlayBlocked = false
                notifyDisplayState()
            }
        }
        cursor?.visibility = View.VISIBLE
        cursorPresentation?.window?.decorView?.visibility = View.VISIBLE
        cursorActive = true
        main.removeCallbacks(hideCursor)
        main.postDelayed(hideCursor, 15000)
    }

    private fun hideCursorNow() {
        if (uhidDragging) {
            uhidDragging = false
            ShizukuBridge.drag(dragDisplayId, cx, cy, 2)
        }
        main.removeCallbacks(hideCursor)
        cursor?.visibility = View.GONE
        cursorPresentation?.window?.decorView?.visibility = View.GONE
        if (shizukuOverlayActive) ShizukuBridge.hideOverlayCursor()
        cursorActive = false
        lastPointerMove = 0L
    }

    private fun removeCursor() {
        main.removeCallbacksAndMessages(verifyOverlayToken)
        if (shizukuOverlayActive) {
            shizukuOverlayActive = false
            shizukuOverlayStatus = ""
            ShizukuBridge.hideOverlayCursor()
        }
        val pres = cursorPresentation
        cursorPresentation = null
        val view = cursor
        cursor = null
        cursorLp = null
        val wm = cursorWm ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
        cursorWm = null
        if (pres != null) {
            try {
                pres.dismiss()
            } catch (_: Exception) {
            }
        } else if (view != null) {
            try {
                wm.removeView(view)
            } catch (_: Exception) {
            }
        }
    }
}

/** Puntero de ratón: flecha blanca con borde negro y sombra, siempre visible en cualquier pantalla. */
class CursorView(context: Context, displaySize: Point? = null) : View(context) {
    var drawCount = 0
        private set
    var attachedDisplayId: Int? = null
        private set

    private val minDim = displaySize?.let { minOf(it.x, it.y) } ?: 0
    val prefW: Int = maxOf(
        (28 * context.resources.displayMetrics.density).toInt(),
        (minDim * 0.032f).toInt(),
        36
    )
    val prefH: Int = (prefW * 1.5f).toInt()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attachedDisplayId = display?.displayId
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(prefW, widthMeasureSpec), resolveSize(prefH, heightMeasureSpec))
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = (2.5f * context.resources.displayMetrics.density).coerceAtLeast(3f)
        strokeJoin = Paint.Join.ROUND
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x77000000
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        drawCount++
        val w = width.toFloat()
        val h = height.toFloat()
        val p = Path()
        p.moveTo(2f, 2f)
        p.lineTo(2f, h * 0.82f)
        p.lineTo(w * 0.27f, h * 0.64f)
        p.lineTo(w * 0.45f, h * 0.97f)
        p.lineTo(w * 0.62f, h * 0.89f)
        p.lineTo(w * 0.45f, h * 0.57f)
        p.lineTo(w * 0.82f, h * 0.57f)
        p.close()
        canvas.save()
        canvas.translate(2f, 3f)
        canvas.drawPath(p, shadow)
        canvas.restore()
        canvas.drawPath(p, fill)
        canvas.drawPath(p, edge)
    }
}

/** Recuadro que marca el elemento seleccionado con la cruceta. */
class RingView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x22FFFFFF
        style = Paint.Style.FILL
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1E88E5.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 12f
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    override fun onDraw(canvas: Canvas) {
        val rect = RectF(6f, 6f, width - 6f, height - 6f)
        canvas.drawRoundRect(rect, 16f, 16f, fill)
        canvas.drawRoundRect(rect, 16f, 16f, outline)
        canvas.drawRoundRect(rect, 16f, 16f, stroke)
    }
}
