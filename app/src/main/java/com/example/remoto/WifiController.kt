package com.example.remoto

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

const val CONTROL_PORT = 47321
const val SERVICE_TYPE = "_controlremoto._tcp."

/** IP wifi de este teléfono (por ejemplo 192.168.1.20) o null si no hay red. */
fun localIpv4(context: Context): String? {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val props = cm.getLinkProperties(cm.activeNetwork) ?: return null
    return props.linkAddresses
        .map { it.address }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { !it.isLoopbackAddress }
        ?.hostAddress
}

private fun androidVersionName(sdk: Int): String = when {
    sdk >= 35 -> "15"
    sdk == 34 -> "14"
    sdk == 33 -> "13"
    sdk >= 31 -> "12"
    sdk == 30 -> "11"
    sdk == 29 -> "10"
    sdk == 28 -> "9"
    else -> sdk.toString()
}

/**
 * Cliente: se conecta por wifi (TCP) a otro teléfono que tenga esta app con el servicio activado
 * y le envía las órdenes como líneas de texto. Si la conexión se cae (por ejemplo tras apagar la pantalla),
 * se vuelve a conectar sola con el mismo PIN.
 */
class WifiController : RemoteController {

    var status by mutableStateOf("")
        private set
    var connected by mutableStateOf(false)
        private set
    var displayCount by mutableIntStateOf(1)
        private set
    var activeDisplayIndex by mutableIntStateOf(0)
        private set
    var secondaryOverlayBlocked by mutableStateOf(false)
        private set
    var displayNote by mutableStateOf("")
        private set
    var inputWarning by mutableStateOf("")
        private set

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var lastHost: String? = null
    private var lastPort = CONTROL_PORT
    private var lastPin = ""
    private var infoText = "Conectado"
    @Volatile
    private var lastWriteAt = 0L
    @Volatile
    private var lastPongAt = 0L
    @Volatile
    private var lastPingSentAt = 0L
    @Volatile
    private var pongSupported = false
    @Volatile
    private var lastReconnectFailAt = 0L
    private val moveLock = Any()
    private var pendingDx = 0
    private var pendingDy = 0
    private var moveQueued = false
    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            val host = lastHost ?: return
            val s = socket
            val now = SystemClock.uptimeMillis()
            if (s != null && !s.isClosed) {
                if (pongSupported && lastPingSentAt > lastPongAt && now - lastPingSentAt > 5000L) {
                    io.execute {
                        if (socket === s && lastHost == host) {
                            closeSocketOnly(s)
                            if (handshake(host, lastPort, lastPin) == 0) {
                                main.post { connected = true; status = infoText }
                            }
                        }
                    }
                } else if (now - lastWriteAt >= 3500L) {
                    lastPingSentAt = now
                    io.execute {
                        if (socket === s) write("PING:")
                    }
                }
            }
            main.postDelayed(this, 3000L)
        }
    }

    private fun startReader(s: Socket, reader: BufferedReader) {
        Thread {
            try {
                while (!s.isClosed) {
                    val line = reader.readLine() ?: break
                    lastPongAt = SystemClock.uptimeMillis()
                    if (line == "PONG") {
                        pongSupported = true
                        continue
                    }
                    if (line.startsWith("DISPLAYS:")) {
                        val parts = line.substringAfter("DISPLAYS:").split("|")
                        val count = (parts.getOrNull(0)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                        val activeIdx = (parts.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, count - 1)
                        val blocked = parts.getOrNull(2) == "1"
                        val note = parts.getOrNull(3) ?: ""
                        val warn = parts.getOrNull(4) ?: ""
                        main.post {
                            if (socket === s) {
                                displayCount = count
                                activeDisplayIndex = activeIdx
                                secondaryOverlayBlocked = blocked
                                displayNote = note
                                inputWarning = warn
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (socket === s && lastHost != null) {
                    closeSocketOnly(s)
                    val host = lastHost
                    if (host != null) {
                        io.execute {
                            if (socket == null && lastHost == host && handshake(host, lastPort, lastPin) == 0) {
                                main.post { connected = true; status = infoText }
                            }
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun closeSocketOnly(s: Socket?) {
        if (s == null) return
        if (socket === s) {
            socket = null
            out = null
        }
        try {
            s.close()
        } catch (_: Exception) {
        }
    }

    /** 0 = conectado, 1 = PIN incorrecto, 2 = no se pudo / rechazado. Se llama desde el hilo de red. */
    private fun handshake(host: String, port: Int, pin: String): Int {
        closeQuietly()
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), 1500)
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = 2000
            val o = s.getOutputStream()
            o.write("HELLO $pin\n".toByteArray(Charsets.UTF_8))
            o.flush()
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val reply = reader.readLine()
            if (reply != null && reply.startsWith("OK")) {
                s.soTimeout = 0
                socket = s
                out = o
                val now = SystemClock.uptimeMillis()
                lastWriteAt = now
                lastPongAt = now
                lastPingSentAt = 0L
                pongSupported = false
                lastReconnectFailAt = 0L
                val fields = reply.removePrefix("OK").trim().split("|")
                val sdk = fields.getOrNull(1)?.trim()?.toIntOrNull()
                val recVer = fields.getOrNull(2)?.trim().orEmpty()
                val verSuffix = if (recVer.isNotEmpty()) " · Receptor v$recVer" else ""
                infoText = when {
                    sdk == null -> "Conectado$verSuffix"
                    sdk >= 33 -> "Conectado · Android ${androidVersionName(sdk)}$verSuffix"
                    else -> "Conectado · Android ${androidVersionName(sdk)} (cruceta compatible)$verSuffix"
                }
                startReader(s, reader)
                0
            } else {
                s.close()
                if (reply == "NO") 1 else 2
            }
        } catch (e: Exception) {
            2
        }
    }

    fun connect(host: String, port: Int, pin: String, onDone: (ok: Boolean, pinWrong: Boolean) -> Unit) {
        status = "Conectando a $host…"
        lastHost = host
        lastPort = port
        lastPin = pin
        lastReconnectFailAt = 0L
        main.removeCallbacks(keepAliveRunnable)
        io.execute {
            val result = handshake(host, port, pin)
            main.post {
                connected = result == 0
                if (result == 0) {
                    main.postDelayed(keepAliveRunnable, 3000L)
                }
                status = when (result) {
                    0 -> infoText
                    1 -> "PIN incorrecto."
                    else -> "No se pudo conectar. Revisa que el servicio esté activado en el otro teléfono y que ambos estén en la misma wifi."
                }
                onDone(result == 0, result == 1)
            }
        }
    }

    fun disconnect() {
        lastHost = null
        main.removeCallbacks(keepAliveRunnable)
        io.execute { closeQuietly() }
        connected = false
        status = "Desconectado"
    }

    fun stop() {
        lastHost = null
        main.removeCallbacks(keepAliveRunnable)
        io.execute { closeQuietly() }
        io.shutdown()
    }

    private fun closeQuietly() {
        val s = socket
        socket = null
        out = null
        try {
            s?.close()
        } catch (e: Exception) {
        }
        main.post {
            displayCount = 1
            activeDisplayIndex = 0
            secondaryOverlayBlocked = false
            displayNote = ""
            inputWarning = ""
        }
    }

    private fun write(line: String): Boolean {
        val o = out ?: return false
        return try {
            synchronized(o) {
                o.write((line + "\n").toByteArray(Charsets.UTF_8))
                o.flush()
            }
            lastWriteAt = SystemClock.uptimeMillis()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun sendLine(line: String) {
        io.execute {
            if (write(line)) return@execute
            // Conexión caída: se intenta reconectar una vez (con enfriamiento para no encolar demoras)
            val host = lastHost
            val now = SystemClock.uptimeMillis()
            if (host != null && now - lastReconnectFailAt >= 1500L) {
                if (handshake(host, lastPort, lastPin) == 0 && write(line)) {
                    main.post {
                        connected = true
                        status = infoText
                    }
                    return@execute
                }
                lastReconnectFailAt = SystemClock.uptimeMillis()
            } else if (host != null) {
                return@execute
            }
            closeQuietly()
            main.post {
                connected = false
                status = if (host == null) "Sin conexión. Elige un dispositivo." else "Conexión perdida. Revisa que el otro teléfono esté encendido y en la misma wifi."
            }
        }
    }

    fun selectDisplay(index: Int, showCursor: Boolean = true) = sendLine("DISP:$index:${if (showCursor) 1 else 0}")
    fun hideMouse() = sendLine("M_HIDE:")

    override fun send(key: Key) = sendLine("K:${key.name}")
    override fun sendText(text: String) = sendLine("T:" + text.replace("\n", " "))
    override fun moveMouse(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        val schedule: Boolean
        synchronized(moveLock) {
            pendingDx += dx
            pendingDy += dy
            schedule = !moveQueued
            moveQueued = true
        }
        if (schedule) {
            io.execute {
                val mx: Int
                val my: Int
                synchronized(moveLock) {
                    mx = pendingDx
                    my = pendingDy
                    pendingDx = 0
                    pendingDy = 0
                    moveQueued = false
                }
                if (mx == 0 && my == 0) return@execute
                if (write("M:$mx,$my")) return@execute
                val host = lastHost
                val now = SystemClock.uptimeMillis()
                if (host != null && now - lastReconnectFailAt >= 1500L) {
                    if (handshake(host, lastPort, lastPin) == 0 && write("M:$mx,$my")) {
                        main.post {
                            connected = true
                            status = infoText
                        }
                        return@execute
                    }
                    lastReconnectFailAt = SystemClock.uptimeMillis()
                }
            }
        }
    }
    override fun click(right: Boolean) = sendLine(if (right) "C:R" else "C:L")
    override fun scroll(amount: Int) = sendLine("S:$amount")
    override fun drag(start: Boolean) = sendLine(if (start) "D:1" else "D:0")
}
