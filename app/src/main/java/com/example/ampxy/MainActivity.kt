package com.example.ampxy

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.delay
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlin.time.Duration.Companion.seconds

// ======== НАСТРОЙКИ ========

// Диагностика: true — писать лог в logcat и на экран, false — тишина (по умолчанию)
private const val DEBUG_DIAG = false

// Время автопоиска сохранённого устройства при запуске
private val AUTO_CONNECT_TIMEOUT = 5.seconds

private const val TARGET_NAME = "XYV122UE"
private const val PREFS_NAME = "ampxy"
private const val PREF_LAST_ADDR = "last_addr"
private const val PREF_LAST_NAME = "last_name"

// ======== ДИАГНОСТИКА ========

private fun diag(msg: String, onLog: ((String) -> Unit)? = null) {
    if (!DEBUG_DIAG) return
    Log.d("AmpXY", msg)
    onLog?.invoke(msg)
}

// ======== ПРОТОКОЛ ========

// Канал протокола: команды — AE10 (WRITE|READ), ответы — AE04 (NOTIFY)
private val SERVICE_UUID = UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb")
private val CMD_UUID = UUID.fromString("0000ae10-0000-1000-8000-00805f9b34fb")
private val NOTIF_UUID = UUID.fromString("0000ae04-0000-1000-8000-00805f9b34fb")
private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

// Хэндшейк — скопирован из родного приложения байт в байт
private val HANDSHAKE = byteArrayOf(
    0x7E, 0x07, 0xAA.toByte(), 0x00, 0x70, 0x01, 0x9F.toByte()
)

// Состояния главного автомата
enum class ConnState { IDLE, SCANNING, CONNECTED }

@SuppressLint("MissingPermission")
class BleController(private val mainHandler: Handler) {
    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var servicesDone = false
    private var subscribed = false

    var onLog: ((String) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null
    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onInputChanged: ((Int) -> Unit)? = null
    var onVolumeChanged: ((Int) -> Unit)? = null

    // Соединение полностью готово к отправке команд:
    // GATT открыт, характеристика найдена, подписка на ответы включена
    val isReady: Boolean
        get() = gatt != null && tx != null && subscribed

    private fun log(msg: String) = diag(msg, onLog)

    private fun safe(block: () -> Unit) {
        try { block() } catch (_: SecurityException) { log("Нет разрешения BLE") }
    }

    fun connect(context: Context, device: BluetoothDevice) {
        disconnect()
        onStatus?.invoke("Подключаюсь…")
        // Запоминаем устройство для автоподключения при следующем запуске
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(PREF_LAST_ADDR, device.address)
            putString(PREF_LAST_NAME, device.name ?: TARGET_NAME)
        }
        servicesDone = false
        subscribed = false
        // mainHandler — колбэки идут с главного потока
        safe {
            gatt = device.connectGatt(
                context, false, callback,
                BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M,
                mainHandler
            )
        }
    }

    fun disconnect() {
        safe { gatt?.disconnect() }
        safe { gatt?.close() }
        gatt = null
        tx = null
        onStatus?.invoke("Отключено")
        onDisconnected?.invoke()
    }

    // Сборка фрейма: 7E [длина всего фрейма] [команда] [данные] [контрольная сумма]
    fun frame(cmd: Int, data: ByteArray = ByteArray(0)): ByteArray {
        val len = 3 + data.size + 1
        val out = ByteArray(len)
        out[0] = 0x7E
        out[1] = len.toByte()
        out[2] = cmd.toByte()
        data.copyInto(out, 3)
        var s = 0
        for (i in 0 until len - 1) s += out[i].toInt() and 0xFF
        out[len - 1] = (s and 0xFF).toByte()
        return out
    }

    fun sendFrame(cmd: Int, data: ByteArray = ByteArray(0)) =
        send(frame(cmd, data))

    fun send(cmd: ByteArray) {
        val g = gatt ?: run { log("Нет подключения"); return }
        val c = tx ?: run { log("Характеристика не готова"); return }
        safe {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, cmd, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                c.value = cmd
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
        }
        log("→ " + cmd.joinToString(" ") { "%02X".format(it) })
    }

    fun setVolume(level: Int) {
        // 7E 0F 1D [vol] 00×11 CS — уровень 0..30
        val data = ByteArray(12)
        data[0] = level.toByte()
        sendFrame(0x1D, data)
        onVolumeChanged?.invoke(level)
    }

    fun inputPrev()  = sendFrame(0x14, byteArrayOf(0)).also { onInputChanged?.invoke(1) } // BT
    fun inputNext()  = sendFrame(0x16, byteArrayOf(0)).also { onInputChanged?.invoke(2) } // AUX
    fun queryVersion() = sendFrame(0x1E, byteArrayOf(0))
    fun queryStatus()  = sendFrame(0x1F, byteArrayOf(0))

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    onStatus?.invoke("Подключено, согласование MTU…")
                    servicesDone = false
                    subscribed = false
                    // Сначала MTU, потом сервисы
                    try { g.requestMtu(185) } catch (_: Exception) {
                        servicesDone = true
                        g.discoverServices()
                    }
                    // Страховка: если onMtuChanged не пришёл — ищем сервисы всё равно
                    mainHandler.postDelayed({
                        if (!servicesDone) g.discoverServices()
                    }, 1500)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    subscribed = false
                    try { g.close() } catch (_: Exception) {}
                    if (gatt === g) {
                        gatt = null
                        tx = null
                    }
                    onStatus?.invoke("Отключено")
                    onDisconnected?.invoke()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (!servicesDone) {
                servicesDone = true
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            servicesDone = true
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Ошибка поиска сервисов: $status")
                return
            }
            val svc = g.getService(SERVICE_UUID)
            val ch = svc?.getCharacteristic(CMD_UUID)
            if (ch == null) {
                log("Сервис AE00 или характеристика AE10 не найдены")
                return
            }
            tx = ch

            val nf = svc.getCharacteristic(NOTIF_UUID)
            if (nf == null) {
                log("AE04 не найдена — ответы платы не увидим")
                return
            }
            if (subscribed) return
            safe {
                g.setCharacteristicNotification(nf, true)
                val cccd = nf.getDescriptor(CCCD_UUID)
                if (cccd == null) {
                    log("Нет дескриптора CCCD — notify не включится")
                } else if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }
        }

        // Хэндшейк и запросы шлём только после подтверждения подписки
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (d.characteristic.uuid != NOTIF_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                subscribed = true
                try {
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                } catch (_: Exception) {}
                log("Подписка активна, шлю хэндшейк")
                send(HANDSHAKE)
                queryVersion()
                queryStatus()
                onConnected?.invoke()
            } else {
                log("Ошибка записи CCCD: код $status")
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != NOTIF_UUID) return
            handleNotification(value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid != NOTIF_UUID) return
            @Suppress("DEPRECATION")
            handleNotification(characteristic.value)
        }
    }

    private fun handleNotification(data: ByteArray) {
        if (data.isEmpty()) return
        val hex = data.joinToString(" ") { "%02X".format(it) }
        if (data[0] == 0x7E.toByte() && data.size >= 4) {
            val cs = data.last().toInt() and 0xFF
            val s = data.dropLast(1).sumOf { it.toInt() and 0xFF } and 0xFF
            val okMark = if (s == cs) "" else " (CS!)"
            val cmd = data[2].toInt() and 0xFF
            val payload = data.drop(3).dropLast(1)
            when (cmd) {
                0x1E -> {
                    val text = payload.toByteArray().toString(Charsets.US_ASCII)
                    log("← Версия: ${text.replace(Regex("[^\\x20-\\x7E]"), "?")}")
                }
                0x20 -> {
                    val text = payload.toByteArray().toString(Charsets.US_ASCII)
                    log("← Имя: ${text.replace(Regex("[^\\x20-\\x7E]"), "?")}")
                }
                0x1F -> if (payload.size >= 3) {
                    val vol = payload[2].toInt() and 0xFF
                    onStatus?.invoke("Статус: громкость $vol/30")
                    onVolumeChanged?.invoke(vol)
                }
                else -> log("← [$hex]$okMark")
            }
            if (cmd != 0x1E && cmd != 0x20) {
                log("← [$hex]$okMark")
            }
        } else {
            log("← [$hex] (${data.size} байт)")
        }
    }
}

// ======== СИНУСОИДЫ НА ФОНЕ ========

@Composable
fun SinWavesBackground() {
    val t = rememberInfiniteTransition(label = "waves")
    val phases = List(3) { i ->
        t.animateFloat(
            0f, (2f * PI).toFloat(),
            infiniteRepeatable(tween(9000 + i * 3500, easing = LinearEasing)),
            label = "p$i"
        )
    }
    val colors = listOf(
        Color(0x8CFF80AB),  // светлый полупрозрачный розовый
        Color(0x73FF4081),  // насыщенный розовый
        Color(0x66FFB3D9)   // нежно-розовый
    )
    val amps = listOf(200f, 176f, 200f)
    val lens = listOf(1500f, 1080f, 2000f)
    val yBase = listOf(0.30f, 0.55f, 0.75f)

    Canvas(Modifier.fillMaxSize()) {
        repeat(3) { i ->
            val p = phases[i].value
            val path = Path()
            var x = 0f
            while (x <= size.width) {
                val y = size.height * yBase[i] + amps[i] * sin(x / lens[i] * (2f * PI).toFloat() + p)
                if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                x += 6f
            }
            drawPath(path, colors[i], style = Stroke(width = 3f))
        }
    }
}

// ======== UI ========

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            App()
        }
    }
}

@Composable
fun App() {
    val context = LocalContext.current
    // Единый контроллер на весь процесс: приложение и сервис пользуются одним соединением
    val ble = remember { BleHub.obtain() }

    val logs = remember { mutableStateListOf("Готов к работе") }
    var status by remember { mutableStateOf("Не подключено") }
    var connState by remember { mutableStateOf(ConnState.IDLE) }
    var menuOpen by remember { mutableStateOf(false) }
    var permissionGranted by remember { mutableStateOf(false) }
    var volume by remember { mutableFloatStateOf(15f) }
    var inputName by remember { mutableStateOf("—") }
    var autoTarget by remember { mutableStateOf<String?>(null) }
    val devices = remember { mutableStateListOf<BluetoothDevice>() }

    ble.onLog = { logs.add(it) }
    ble.onStatus = { status = it }
    ble.onConnected = { connState = ConnState.CONNECTED }
    ble.onDisconnected = { connState = ConnState.IDLE }
    ble.onInputChanged = { inputName = if (it == 1) "BT" else "AUX" }
    ble.onVolumeChanged = { if (it in 0..30) volume = it.toFloat() }

    val needed = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun hasBlePermissions(): Boolean = needed.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    val scanCallback = remember {
        object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                val name = result.scanRecord?.deviceName

                // Автоподключение по сохранённому адресу
                if (autoTarget != null && d.address.equals(autoTarget, ignoreCase = true)) {
                    val adder = autoTarget
                    autoTarget = null
                    status = "Нашёл $adder, подключаюсь…"
                    ble.connect(context, d)
                    return
                }

                // Ручной поиск по имени
                if (name != null && name.contains(TARGET_NAME, ignoreCase = true) &&
                    devices.none { it.address == d.address }
                ) {
                    devices.add(d)
                    diag("Найдено: $name (${d.address})") { logs.add(it) }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                connState = ConnState.IDLE
                autoTarget = null
                diag("Скан прервался, код $errorCode") { logs.add(it) }
            }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            permissionGranted = true
        } else {
            status = "Нет разрешений — скан невозможен"
        }
    }

    fun stopScan() {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    fun beginScan(filter: ScanFilter) {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            status = "Bluetooth выключен — включите его в настройках"
            return
        }
        devices.clear()
        connState = ConnState.SCANNING
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            adapter.bluetoothLeScanner.startScan(listOf(filter), settings, scanCallback)
        } catch (_: SecurityException) {
            status = "Нет разрешения на сканирование"
        }
    }

    fun startScan() {
        if (!hasBlePermissions()) {
            permLauncher.launch(needed.toTypedArray())
            return
        }
        beginScan(ScanFilter.Builder().setDeviceName(TARGET_NAME).build())
    }

    fun startScanByAddress(addr: String) {
        if (!hasBlePermissions()) {
            permLauncher.launch(needed.toTypedArray())
            return
        }
        beginScan(ScanFilter.Builder().setDeviceAddress(addr).build())
    }

    LaunchedEffect(permissionGranted) {
        if (permissionGranted) {
            permissionGranted = false
            startScan()
        }
    }

    // Автоподключение при запуске: ищем сохранённый адрес до 5 секунд
    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val addr = prefs.getString(PREF_LAST_ADDR, null) ?: return@LaunchedEffect
        if (!hasBlePermissions()) return@LaunchedEffect
        status = "Автопоиск ${prefs.getString(PREF_LAST_NAME, addr)}…"
        autoTarget = addr
        startScanByAddress(addr)
        delay(AUTO_CONNECT_TIMEOUT)
        if (autoTarget != null) {
            autoTarget = null
            stopScan()
            connState = ConnState.IDLE
            status = "Устройство не найдено за 5 с"
        }
    }

    // Мерцание кнопки во время поиска: альфа ходит 0,35..1
    val pulseTransition = rememberInfiniteTransition(label = "pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "pulseAlpha"
    )
    val buttonAlpha = if (connState == ConnState.SCANNING) pulse else 1f

    Box(modifier = Modifier.fillMaxSize()) {
        // Волны — позади всего интерфейса, на весь экран
        SinWavesBackground()

        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("AmpXY V1.22 UE", fontSize = 20.sp)
            Text(status, fontSize = 14.sp)
            Text("Вход: $inputName   Громкость: ${volume.toInt()}/30", fontSize = 14.sp)

            // Единственная кнопка-автомат: поиск → меню устройств → подключено
            Box {
                val label = when (connState) {
                    ConnState.IDLE -> "Искать XYV122UE"
                    ConnState.SCANNING ->
                        if (devices.isEmpty()) "Ищу…" else "Найдено: ${devices.size}"
                    ConnState.CONNECTED -> "Отключить"
                }
                Button(
                    onClick = {
                        when (connState) {
                            ConnState.IDLE -> startScan()
                            ConnState.SCANNING -> menuOpen = true
                            ConnState.CONNECTED -> ble.disconnect()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(buttonAlpha)
                ) { Text(label) }

                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    devices.forEach { d ->
                        DropdownMenuItem(
                            text = { Text(d.name ?: d.address) },
                            onClick = {
                                menuOpen = false
                                stopScan()
                                ble.connect(context, d)
                            }
                        )
                    }
                    if (devices.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text("Пока ничего не найдено") },
                            onClick = {}
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Остановить поиск") },
                        onClick = {
                            menuOpen = false
                            stopScan()
                            connState = ConnState.IDLE
                        }
                    )
                }
            }

            Slider(
                value = volume,
                onValueChange = { volume = it },
                valueRange = 0f..30f,
                steps = 29,
                onValueChangeFinished = { ble.setVolume(volume.toInt()) }
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { ble.inputPrev() },
                    modifier = Modifier.weight(1f)
                ) { Text("BT") }
                Button(
                    onClick = { ble.inputNext() },
                    modifier = Modifier.weight(1f)
                ) { Text("AUX") }
            }

            if (DEBUG_DIAG) {
                Text("Лог:", fontSize = 12.sp)
                LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    items(logs) { line ->
                        Text(line, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
