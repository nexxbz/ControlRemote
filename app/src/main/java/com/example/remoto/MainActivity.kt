package com.example.remoto

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var controller: WifiController
    private lateinit var bt: BtHidController
    private lateinit var hybrid: HybridController
    private lateinit var settings: AppSettings
    private var remoteVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = WifiController()
        bt = BtHidController(applicationContext)
        hybrid = HybridController(controller, bt)
        settings = AppSettings(this)
        val prefs = getSharedPreferences("ajustes", Context.MODE_PRIVATE)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                App(prefs, controller, bt, hybrid, settings) { remoteVisible = it }
            }
        }
    }

    // Botones de volumen del teléfono -> volumen del otro teléfono (si se activó en Ajustes)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (remoteVisible && settings.volumeKeys) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                hybrid.send(Key.VOL_UP)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                hybrid.send(Key.VOL_DOWN)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        controller.stop()
        bt.stop()
        super.onDestroy()
    }
}

private enum class Screen { DEVICES, REMOTE, RECEIVER, SETTINGS }

@Composable
fun App(
    prefs: SharedPreferences,
    controller: WifiController,
    bt: BtHidController,
    hybrid: HybridController,
    settings: AppSettings,
    onRemoteVisible: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { PeerStore(context) }

    var screen by remember { mutableStateOf(Screen.DEVICES) }
    var saved by remember { mutableStateOf(store.load()) }
    val discovered = remember { mutableStateListOf<Peer>() }
    var selectedName by remember { mutableStateOf<String?>(null) }
    var askPin by remember { mutableStateOf<Peer?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var pinText by remember { mutableStateOf(ReceiverPin.get(context)) }
    var showHelp by remember { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf<UpdateInfo?>(null) }
    var progress by remember { mutableStateOf<Int?>(null) }
    var signatureMismatchApk by remember { mutableStateOf<java.io.File?>(null) }
    var autoTried by remember { mutableStateOf(false) }
    var showBt by remember { mutableStateOf(false) }
    var btGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < 31 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        )
    }
    val btLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        btGranted = result[Manifest.permission.BLUETOOTH_CONNECT] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
    fun requestBt() {
        if (Build.VERSION.SDK_INT >= 31) {
            btLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE))
        }
    }
    // El modo Bluetooth solo se inicia cuando se abre su ventana
    LaunchedEffect(showBt, btGranted) { if (showBt && btGranted) bt.start() }

    LaunchedEffect(screen) { onRemoteVisible(screen == Screen.REMOTE) }

    // Al volver a la app (por ejemplo de Accesibilidad o Teclado) se actualiza el estado
    DisposableEffect(Unit) {
        val lifecycle = (context as ComponentActivity).lifecycle
        val lifecycleObserver = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycle.addObserver(lifecycleObserver)
        val settingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                tick++
            }
        }
        val cr = context.contentResolver
        cr.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, settingsObserver)
        cr.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS), false, settingsObserver)
        cr.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, settingsObserver)
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            cr.unregisterContentObserver(settingsObserver)
        }
    }

    val ownIp = remember(tick) { localIpv4(context) }

    // Búsqueda de teléfonos con la app en la red (se pausa en la pantalla de control para reducir latencia wifi)
    DisposableEffect(tick, screen) {
        if (screen == Screen.REMOTE) {
            onDispose {}
        } else {
            val d = WifiDiscovery(
                context,
                onFound = { p ->
                    if (p.host != ownIp) {
                        val i = discovered.indexOfFirst { it.name == p.name }
                        if (i >= 0) discovered[i] = p else discovered.add(p)
                    }
                },
                onLost = { name -> discovered.removeAll { it.name == name } }
            )
            d.start()
            onDispose { d.stop() }
        }
    }

    val peers = mergePeers(saved, discovered.toList())
    val online = discovered.map { it.name }.toSet()

    fun savePeer(p: Peer) {
        saved = saved.filter { it.name != p.name } + p
        store.save(saved)
    }

    fun connectPeer(p: Peer, pin: String) {
        controller.connect(p.host, p.port, pin) { ok, pinWrong ->
            if (ok) {
                savePeer(Peer(p.name, p.host, p.port, pin, p.fav, p.auto))
                selectedName = p.name
                screen = Screen.REMOTE
            } else if (pinWrong) {
                askPin = p
            }
        }
    }

    // Conexión automática: solo para el dispositivo que se marcó con "Conexión automática"
    LaunchedEffect(discovered.size) {
        if (!autoTried && screen == Screen.DEVICES) {
            val p = peers.firstOrNull { it.auto && it.pin != null && it.name in online }
            val pin = p?.pin
            if (p != null && pin != null) {
                autoTried = true
                connectPeer(p, pin)
            }
        }
    }

    // Al abrir la app: ¿hay una versión más nueva en GitHub?
    LaunchedEffect(Unit) { update = Updater.check().update }

    when (screen) {
        Screen.DEVICES -> DevicesScreen(
            status = controller.status,
            favorites = peers.filter { it.fav },
            others = peers.filter { !it.fav },
            online = online,
            onPick = { p ->
                val pin = p.pin
                if (pin != null) connectPeer(p, pin) else askPin = p
            },
            onToggleFav = { p -> savePeer(p.copy(fav = !p.fav)) },
            onToggleAuto = { p ->
                // solo un dispositivo puede tener conexión automática
                saved = saved.map { it.copy(auto = false) }
                savePeer(p.copy(auto = !p.auto))
            },
            onForget = { p ->
                saved = saved.filter { it.name != p.name }
                store.save(saved)
            },
            onAdd = { p -> savePeer(p) },
            onReceiver = { screen = Screen.RECEIVER },
            onHelp = { showHelp = true },
            onSettings = { screen = Screen.SETTINGS }
        )
        Screen.REMOTE -> {
            BackHandler { screen = Screen.DEVICES }
            RemoteScreen(
                deviceName = selectedName ?: "Control",
                status = hybrid.statusText,
                controller = hybrid,
                settings = settings,
                displayCount = hybrid.displayCount,
                activeDisplayIndex = hybrid.activeDisplayIndex,
                secondaryOverlayBlocked = hybrid.secondaryOverlayBlocked,
                displayNote = hybrid.displayNote,
                inputWarning = hybrid.inputWarning,
                onSelectDisplay = { idx, showCursor -> hybrid.selectDisplay(idx, showCursor) },
                onHideMouse = { hybrid.hideMouse() },
                onKeyboard = { showKeyboard = true },
                onBluetooth = {
                    showBt = true
                    if (!btGranted) requestBt()
                },
                onDevices = { screen = Screen.DEVICES },
                onDisconnect = { controller.disconnect(); bt.disconnect(); screen = Screen.DEVICES }
            )
        }
        Screen.RECEIVER -> {
            LaunchedEffect(tick) { ShizukuBridge.tryBindIfPermitted(context) }
            val enabled = remember(tick) { isServiceEnabled(context) }
            val imeEnabled = remember(tick) { RemoteKeyboardService.isEnabled(context) }
            val imeSelected = remember(tick) { RemoteKeyboardService.isSelected(context) }
            val canWrite = remember(tick) { Settings.System.canWrite(context) }
            val canOverlay = remember(tick) { Settings.canDrawOverlays(context) }
            ReceiverScreen(
                enabled = enabled,
                imeEnabled = imeEnabled,
                imeSelected = imeSelected,
                pin = pinText,
                ip = ownIp,
                canWriteSettings = canWrite,
                canDrawOverlays = canOverlay,
                shizukuAvailable = ShizukuBridge.available,
                shizukuConnected = ShizukuBridge.connected,
                shizukuUhid = ShizukuBridge.uhidActive,
                shizukuDetail = ShizukuBridge.statusDetail,
                onOpenAccessibility = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                onOpenAppInfo = {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    )
                },
                onOpenImeSettings = { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                onSelectIme = { RemoteKeyboardService.showPicker(context) },
                onOpenWriteSettings = {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                    )
                },
                onOpenOverlaySettings = {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    )
                },
                onConnectShizuku = {
                    if (!ShizukuBridge.requestOrConnect(context)) {
                        Toast.makeText(context, "Inicia Shizuku en este teléfono primero (por ADB o Depuración inalámbrica).", Toast.LENGTH_LONG).show()
                    }
                },
                onNewPin = { pinText = ReceiverPin.renew(context) },
                onBack = { screen = Screen.DEVICES }
            )
        }
        Screen.SETTINGS -> SettingsScreen(
            settings = settings,
            version = BuildConfig.VERSION_NAME,
            onCheckUpdate = {
                scope.launch {
                    val r = Updater.check()
                    if (r.update != null) update = r.update
                    else Toast.makeText(context, r.message, Toast.LENGTH_LONG).show()
                }
            },
            onBack = { screen = Screen.DEVICES }
        )
    }

    val ap = askPin
    if (ap != null) {
        var pin by remember(ap) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askPin = null },
            title = { Text("PIN de ${ap.name}") },
            text = {
                Column {
                    Text("Escribe el PIN de 6 dígitos que aparece en el otro teléfono, en \"Este teléfono\".")
                    OutlinedTextField(
                        pin, { pin = it.filter(Char::isDigit).take(6) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = pin.length == 6, onClick = { askPin = null; connectPeer(ap, pin) }) { Text("Conectar") }
            },
            dismissButton = { TextButton(onClick = { askPin = null }) { Text("Cancelar") } }
        )
    }

    if (showKeyboard) KeyboardSheet(hybrid, settings.clearAfterSend) { showKeyboard = false }

    if (showBt) {
        BluetoothDialog(
            bt = bt,
            hasPermission = btGranted,
            onRequestPermission = { requestBt() },
            onVisible = {
                val i = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                try {
                    context.startActivity(i)
                } catch (e: Exception) {
                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
            },
            onBluetoothSettings = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
            onDismiss = { showBt = false }
        )
    }

    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text("Ayuda") },
            text = {
                Text(
                    "Instala esta misma app en los dos teléfonos y conéctalos a la misma wifi.\n\n" +
                        "En el teléfono que quieres controlar: toca \"Este teléfono\", activa el servicio en " +
                        "Accesibilidad y anota el PIN.\n\n" +
                        "En este teléfono: espera a que aparezca en la lista, tócalo y escribe el PIN. " +
                        "Si no aparece, agrégalo por su IP.\n\n" +
                        "Menú ⋮ de cada dispositivo: favoritos y conexión automática.\n\n" +
                        "Si el servicio no se deja activar, permite los ajustes restringidos en la info de la app."
                )
            },
            confirmButton = { TextButton(onClick = { showHelp = false }) { Text("Entendido") } }
        )
    }

    val u = update
    if (u != null) {
        val p = progress
        if (p == null) {
            AlertDialog(
                onDismissRequest = { update = null },
                title = { Text("Actualización disponible") },
                text = { Text("Hay una nueva versión (${u.versionName}). ¿Desea descargar esta actualización?") },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            progress = 0
                            try {
                                val apk = Updater.download(context, u) { progress = it }
                                progress = null
                                update = null
                                if (!Updater.hasMatchingSignature(context, apk)) {
                                    signatureMismatchApk = apk
                                } else if (!Updater.install(context, apk)) {
                                    Toast.makeText(
                                        context,
                                        "Permite instalar desde esta app y vuelve a abrirla para actualizar.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            } catch (e: Exception) {
                                progress = null
                                Toast.makeText(
                                    context,
                                    "No se pudo descargar la actualización: ${e.message ?: "error de red"}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }) { Text("Aceptar") }
                },
                dismissButton = { TextButton(onClick = { update = null }) { Text("Rechazar") } }
            )
        } else {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Descargando actualización…") },
                text = { LinearProgressIndicator(progress = { p / 100f }) },
                confirmButton = {}
            )
        }
    }

    val mismatchFile = signatureMismatchApk
    if (mismatchFile != null) {
        AlertDialog(
            onDismissRequest = { signatureMismatchApk = null },
            title = { Text("Firma distinta") },
            text = {
                Text(
                    "La actualización se descargó bien, pero fue firmada con otra clave distinta a la de esta app instalada " +
                        "(ocurre si falta el archivo app/debug.keystore original en el repositorio). " +
                        "Android no permite actualizar encima con distinta firma: desinstala esta versión e instala la nueva manualmente."
                )
            },
            confirmButton = {
                TextButton(onClick = { signatureMismatchApk = null }) { Text("Entendido") }
            },
            dismissButton = {
                TextButton(onClick = {
                    signatureMismatchApk = null
                    Updater.install(context, mismatchFile)
                }) { Text("Intentar instalar") }
            }
        )
    }
}
