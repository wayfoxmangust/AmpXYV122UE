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
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// ======== НАСТРОЙКИ ========

// Диагностика: true — писать лог в logcat и на экран, false — тишина (по умолчанию)
private const val DEBUG_DIAG = false

// Время автопоиска сохранённого устройства при запуске
private val AUTO_CONNECT_TIMEOUT = 5.seconds

// Время затухания последнего кадра скан-ролика
private val SCAN_VIDEO_FADE = 5.seconds

// Время затухания последнего кадра финального ролика
private val CONNECT_VIDEO_FADE = 5.seconds

// Прозрачность роликов: 1.0 — непрозрачно, 0.6 — фон просвечивает на 40%
private const val SCAN_VIDEO_ALPHA = 0.6f
private const val CONNECT_VIDEO_ALPHA = 0.6f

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

// Источники по протоколу: SD 03 · USB 04 · BT 14 · sound card 15/17 · AUX 16
const val SRC_SD = 0x03
const val SRC_USB = 0x04
const val SRC_BT = 0x14
const val SRC_AUX = 0x16

// Порядок перебора входов одной кнопкой. Если какие-то из них
// на плате не используются — просто уберите из списка
private val SOURCES_ORDER = listOf(SRC_BT, SRC_AUX, SRC_SD, SRC_USB)

fun sourceName(code: Int): String = when (code) {
    SRC_SD -> "SD"
    SRC_USB -> "USB"
    SRC_BT -> "BT"
    0x15, 0x17 -> "SCARD"
    SRC_AUX -> "AUX"
    else -> "—"
}

// EQ-пресеты по протоколу: 09 normal … 0E country, кастомный 0F — не перебираем
private val EQ_ORDER = listOf(
    0x09 to "Normal",
    0x0A to "Rock",
    0x0B to "Pop",
    0x0C to "Classical",
    0x0D to "Jazz",
    0x0E to "Country"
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
    var onVolumeChanged: ((Int) -> Unit)? = null
    // Колбэки инициализации: реальные значения с платы приходят статус-фреймами
    var onSourceChanged: ((Int) -> Unit)? = null
    var onEffectChanged: ((Int) -> Unit)? = null
    var onPlayChanged: ((Boolean) -> Unit)? = null

    // Последние подтверждённые платой значения; null — статус ещё не приходил.
    // knownEffect UI не использует (кнопка EQ перебирает пресеты), но храним
    // для будущих задач
    var knownSource: Int? = null
        private set
    var knownEffect: Int? = null
        private set
    var knownVolume: Int? = null
        private set

    // Контекст для prefs и виджета — applicationContext,
    // чтобы не держать ссылку на активность
    private var appCtx: Context? = null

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
        appCtx = context.applicationContext
        onStatus?.invoke("Подключаюсь…")
        // Запоминаем устройство для автоподключения при следующем запуске
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(PREF_LAST_ADDR, device.address)
            putString(PREF_LAST_NAME, device.name ?: TARGET_NAME)
        }
        servicesDone = false
        subscribed = false
        // mainHandler — колбэки идут с главного потока.
        // Оверлоад с Handler помечен deprecated, но недепрекейтеный вариант
        // с Executor в этом SDK имеет другую сигнатуру — миграция в бэклоге.
        safe {
            @Suppress("DEPRECATION")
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

    // Сборка фрейма по протоколу: 7E LEN CMD [payload] SUM_H SUM_L.
    // LEN — полная длина фрейма, включая 7E и оба байта чексуммы.
    // SUM — 16-битная сумма всех байтов до чексуммы, big-endian.
    fun frame(cmd: Int, data: ByteArray = ByteArray(0)): ByteArray {
        val len = 3 + data.size + 2
        val out = ByteArray(len)
        out[0] = 0x7E
        out[1] = len.toByte()
        out[2] = cmd.toByte()
        data.copyInto(out, 3)
        var s = 0
        for (i in 0 until len - 2) s += out[i].toInt() and 0xFF
        out[len - 2] = ((s / 256) and 0xFF).toByte()
        out[len - 1] = (s % 256).toByte()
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
        // 7E 0F 1D VV 00×9 — уровень 0..30 абсолютным значением
        val data = ByteArray(10)
        data[0] = level.toByte()
        sendFrame(0x1D, data)
        // Оптимистичное обновление: виджет видит результат сразу,
        // статус с платы потом подтвердит или скорректирует
        knownVolume = level
        onVolumeChanged?.invoke(level)
        persistWidget(vol = level)
    }

    // Источники и пресеты EQ — короткие команды без payload: 7E 05 <код>
    fun setSource(code: Int) {
        sendFrame(code)
        persistWidget(idx = widgetIdx(code))
    }
    fun setEffect(code: Int) = sendFrame(code)
    fun queryVersion() = sendFrame(0x1E)
    fun queryStatus() = sendFrame(0x1F)

    // Чтение AE10 — полный refresh: плата вернёт статус-фрейм и
    // дополнительно запушит настройки (1F) и имя (20) нотификациями
    fun readStatus() {
        val g = gatt ?: return
        val c = tx ?: return
        safe { g.readCharacteristic(c) }
    }

    // Индекс для двухпозиционного виджета: BT → 0, AUX → 1,
    // остальные источники виджет покажет как BT — он двухпозиционный
    private fun widgetIdx(code: Int): Int = when (code) {
        SRC_BT -> 0
        SRC_AUX -> 1
        else -> 0
    }

    // Единая точка записи состояния виджета: prefs + перерисовка
    private fun persistWidget(idx: Int? = null, vol: Int? = null) {
        val ctx = appCtx ?: return
        val p = ctx.getSharedPreferences(AmpBleService.PREFS, Context.MODE_PRIVATE)
        if (idx != null) p.edit { putInt(AmpBleService.KEY_INPUT, idx) }
        if (vol != null) p.edit { putInt(AmpBleService.KEY_VOL, vol) }
        if (idx != null || vol != null) AmpWidgetProvider.updateAll(ctx)
    }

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

        // Хэндшейк, запросы и первичное чтение статуса — только после подписки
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
                // Полная инициализация состояния: статус + настройки + имя
                readStatus()
                onConnected?.invoke()
            } else {
                log("Ошибка записи CCCD: код $status")
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (characteristic.uuid != CMD_UUID) return
            if (value.isNotEmpty()) log("← read: " + value.joinToString(" ") { "%02X".format(it) })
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

    // Разбор ответов платы. Особенность протокола: в статус-фреймах
    // (LEN 0B и 0F) байта команды нет — вместо него два байта токена,
    // поля SRC/PLAY/VOL/LOOP/EFF начинаются с байта 4
    private fun handleNotification(data: ByteArray) {
        if (data.isEmpty()) return
        val hex = data.joinToString(" ") { "%02X".format(it) }
        if (data[0] != 0x7E.toByte() || data.size < 5) {
            log("← [$hex] (${data.size} байт)")
            return
        }
        val declared = data[1].toInt() and 0xFF
        val okLen = declared == data.size
        var s = 0
        for (i in 0 until data.size - 2) s += data[i].toInt() and 0xFF
        val csOk = (s / 256) == (data[data.size - 2].toInt() and 0xFF) &&
                (s % 256) == (data.last().toInt() and 0xFF)
        val mark = (if (okLen) "" else " LEN!") + (if (csOk) "" else " CS!")

        // Статус-фрейм: 7E 0B T1 T2 SRC PLAY VOL LOOP EFF ss ss
        // или 7E 0F T1 T2 SRC PLAY VOL LOOP EFF V1 V2 V3 V4 ss ss
        if ((declared == 0x0B || declared == 0x0F) && data.size >= 9) {
            val src = data[4].toInt() and 0xFF
            val play = data[5].toInt() and 0xFF
            val vol = data[6].toInt() and 0xFF
            val loop = data[7].toInt() and 0xFF
            val eff = data[8].toInt() and 0xFF
            // Фиксация подтверждённого состояния + запись в виджет
            knownSource = src
            knownEffect = eff
            if (vol in 0..30) knownVolume = vol
            persistWidget(
                idx = widgetIdx(src),
                vol = if (vol in 0..30) vol else null
            )
            val ver = if (declared == 0x0F && data.size >= 13)
                data.copyOfRange(9, 13).toString(Charsets.US_ASCII) + " " else ""
            log("← Статус: SRC=%02X PLAY=%02X VOL=$vol LOOP=%02X EFF=%02X $ver$mark"
                .format(src, play, loop, eff))
            onSourceChanged?.invoke(src)
            onPlayChanged?.invoke(play == 0x02)
            if (vol in 0..30) onVolumeChanged?.invoke(vol)
            onEffectChanged?.invoke(eff)
            return
        }

        val cmd = data[2].toInt() and 0xFF
        val payload = data.copyOfRange(3, data.size - 2)
        when (cmd) {
            0x1E -> {
                val text = payload.toString(Charsets.US_ASCII)
                    .replace(Regex("[^\\x20-\\x7E]"), "?")
                log("← Версия: $text$mark")
            }
            0x1F -> {
                // Настройки: 7E 10 1F TONE PWEN VOL P1..P4 ss ss
                if (payload.size >= 3) {
                    val vol = payload[2].toInt() and 0xFF
                    if (vol in 0..30) onVolumeChanged?.invoke(vol)
                }
                log("← Настройки: [$hex]$mark")
            }
            0x20 -> {
                val text = payload.take(10).toByteArray().toString(Charsets.US_ASCII)
                    .replace(Regex("[^\\x20-\\x7E]"), "?")
                log("← Имя: $text$mark")
            }
            else -> log("← [$hex]$mark")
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

// ======== ВИДЕО: ОБЩАЯ БАЗА ========

// Ролик внизу экрана с сохранением пропорций.
// Плеер — MediaPlayer поверх TextureView: альфа и затухание
// применяются гарантированно, в отличие от VideoView/SurfaceView.
// Высота полосы считается из реального соотношения сторон кадра.
@Composable
private fun BottomVideo(
    resourceId: Int,
    modifier: Modifier,
    holdOnLastFrame: Duration,
    fadeOut: Duration,
    onLoopEnd: () -> Unit,
    restartAfterPause: Boolean,
    videoAlpha: Float = 1f
) {
    val context = LocalContext.current
    val windowInfo = LocalWindowInfo.current
    val density = LocalDensity.current
    // Пока метаданные не загружены — считаем ролик 16:9,
    // после onPrepared подставляем реальное соотношение сторон
    var aspect by remember { mutableFloatStateOf(16f / 9f) }
    val widthDp = with(density) { windowInfo.containerSize.width.toDp() }
    val videoHeight = widthDp / aspect

    // Свежая ссылка на колбэк, чтобы завершение не поймало устаревшую лямбду
    val onLoopEndCurrent by rememberUpdatedState(onLoopEnd)

    // Ролик доиграл: дальше фазой управляет LaunchedEffect
    var ended by remember { mutableStateOf(false) }

    // Затухание: 1 — полноцветно, 0 — полностью прозрачно
    val fade = remember { Animatable(1f) }

    // Плеер живёт в состоянии, доступен и колбэкам, и LaunchedEffect
    val player = remember { MediaPlayer() }

    DisposableEffect(Unit) {
        onDispose {
            player.setSurface(null)
            player.release()
        }
    }

    // Финализация после конца ролика — управляется состоянием, а не потоком плеера
    LaunchedEffect(ended) {
        if (!ended) return@LaunchedEffect
        if (restartAfterPause) {
            // Скан-ролик: пауза на последнем кадре, потом рестарт с начала
            delay(holdOnLastFrame)
            player.seekTo(0)
            player.start()
            ended = false
        } else if (fadeOut > Duration.ZERO) {
            // Ролик: последний кадр тает fadeOut,
            // затем поле плеера уходит с экрана
            fade.animateTo(0f, tween(fadeOut.inWholeMilliseconds.toInt()))
            onLoopEndCurrent()
        } else {
            delay(holdOnLastFrame)
            onLoopEndCurrent()
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        st: SurfaceTexture, width: Int, height: Int
                    ) {
                        try {
                            player.setSurface(Surface(st))
                            // Современная замена устаревшему setAudioStreamType
                            player.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build()
                            )
                            player.setDataSource(
                                context,
                                "android.resource://${context.packageName}/$resourceId".toUri()
                            )
                            player.isLooping = false
                            player.setVolume(0f, 0f)   // без звука; убери, если нужен звук
                            player.setOnPreparedListener { mp ->
                                if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                                    aspect = mp.videoWidth.toFloat() / mp.videoHeight
                                }
                                mp.start()
                            }
                            player.setOnCompletionListener { ended = true }
                            player.prepareAsync()
                        } catch (_: Exception) {
                            // Источник недоступен — молча ничего не играем
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(
                        st: SurfaceTexture, width: Int, height: Int
                    ) {}

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        player.stop()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .height(videoHeight)
            .alpha(videoAlpha * fade.value)
    )
}

// Скан-ролик t3.mp4: играет один раз без звука, после конца
// последний кадр плавно тает 5 секунд, затем onFinished гасит поле.
@Composable
fun ScanVideoBottom(modifier: Modifier, onFinished: () -> Unit) {
    BottomVideo(
        resourceId = R.raw.t3,
        modifier = modifier,
        holdOnLastFrame = Duration.ZERO,
        fadeOut = SCAN_VIDEO_FADE,
        onLoopEnd = onFinished,
        restartAfterPause = false,
        videoAlpha = SCAN_VIDEO_ALPHA
    )
}

// Финальный ролик tf.mp4: играет один раз, последний кадр плавно тает
// за 5 секунд, затем вызывается onFinished — поле плеера уходит с экрана.
// Запускается по подключению и по переключению входа на AUX.
@Composable
fun ConnectVideoBottom(modifier: Modifier, onFinished: () -> Unit) {
    BottomVideo(
        resourceId = R.raw.tf,
        modifier = modifier,
        holdOnLastFrame = Duration.ZERO,
        fadeOut = CONNECT_VIDEO_FADE,
        onLoopEnd = onFinished,
        restartAfterPause = false,
        videoAlpha = CONNECT_VIDEO_ALPHA
    )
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
    // null — значения ещё не подтверждены платой, кнопки ждут статус
    var srcCode by remember { mutableStateOf<Int?>(null) }
    var eqCode by remember { mutableStateOf<Int?>(null) }
    var playing by remember { mutableStateOf(false) }
    var autoTarget by remember { mutableStateOf<String?>(null) }
    var showScanVideo by remember { mutableStateOf(true) }
    var showConnectVideo by remember { mutableStateOf(false) }
    val devices = remember { mutableStateListOf<BluetoothDevice>() }

    ble.onLog = { logs.add(it) }
    ble.onStatus = { status = it }
    ble.onConnected = {
        connState = ConnState.CONNECTED
        // До первого статус-фрейма держим значения неизвестными
        srcCode = null
        eqCode = null
        playing = false
        showConnectVideo = true   // подключение готово — играем финальный ролик
    }
    ble.onDisconnected = {
        connState = ConnState.IDLE
        srcCode = null
        eqCode = null
        showConnectVideo = false  // при обрыве финальный ролик не нужен
    }
    // Prefs и виджет обновляет контроллер, UI здесь только показывает
    ble.onVolumeChanged = {
        volume = it.toFloat()
    }
    ble.onSourceChanged = { src ->
        srcCode = src
        // Переключение на AUX: финальный ролик, он сам погаснет
        if (src == SRC_AUX) showConnectVideo = true
    }
    ble.onEffectChanged = { eqCode = it }
    ble.onPlayChanged = { playing = it }

    val needed = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.POST_NOTIFICATIONS)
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
        // bluetoothLeScanner возвращает null, пока BT ещё поднимается
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            status = "Сканер недоступен — Bluetooth ещё не готов"
            return
        }
        devices.clear()
        connState = ConnState.SCANNING
        showScanVideo = true   // новый поиск — скан-ролик играет заново
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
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

    // Следующий вход в цикле перебора. Если текущий не входит в список
    // (плата стоит на неизвестном источнике) — начинаем с первого
    fun nextSource(cur: Int?): Int {
        val idx = cur?.let { c -> SOURCES_ORDER.indexOf(c) }
        return SOURCES_ORDER[if (idx == null || idx < 0) 0 else (idx + 1) % SOURCES_ORDER.size]
    }

    // Следующий EQ-пресет. Кастомный (0F) в перебор не входит:
    // если плата сейчас на нём — первый клик возвращает Normal
    fun nextEffect(cur: Int?): Int {
        val idx = cur?.let { c -> EQ_ORDER.indexOfFirst { it.first == c } }
        return EQ_ORDER[if (idx == null || idx < 0) 0 else (idx + 1) % EQ_ORDER.size].first
    }

    fun eqName(cur: Int?): String {
        if (cur == null) return "—"
        if (cur == 0x0F) return "Custom"
        return EQ_ORDER.firstOrNull { it.first == cur }?.second ?: "—"
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Волны — позади всего интерфейса, на весь экран
        SinWavesBackground()

        // Скан-ролик внизу: от запуска до подключения;
        // после затухания последнего кадра поле уходит
        if (connState != ConnState.CONNECTED && showScanVideo) {
            ScanVideoBottom(
                modifier = Modifier.align(Alignment.BottomCenter),
                onFinished = { showScanVideo = false }
            )
        }

        // Финальный ролик: по подключению и по переключению на AUX;
        // последний кадр тает 5 секунд, затем поле гаснет
        if (showConnectVideo) {
            ConnectVideoBottom(
                modifier = Modifier.align(Alignment.BottomCenter),
                onFinished = { showConnectVideo = false }
            )
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("AmpXY V1.22 UE", fontSize = 20.sp)
            Text(status, fontSize = 14.sp)
            Text(
                "Вход: ${srcCode?.let(::sourceName) ?: "—"}   " +
                        "Громкость: ${volume.toInt()}/30" +
                        if (playing) "   ▶" else "",
                fontSize = 14.sp
            )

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

            @Suppress("DEPRECATION")
            Slider(
                value = volume,
                onValueChange = { volume = it },
                valueRange = 0f..30f,
                steps = 29,
                onValueChangeFinished = { ble.setVolume(volume.toInt()) }
            )

            // Пиктограммы вместо текстовых кнопок: Sync — цикл перебора входов,
            // Equalizer — пресеты. Под иконкой — текущее состояние платы
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (connState == ConnState.CONNECTED) {
                            val target = nextSource(srcCode)
                            ble.setSource(target)
                            srcCode = target
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Icon(Icons.Outlined.Sync, contentDescription = "Переключить вход")
                        Text(srcCode?.let(::sourceName) ?: "Вход", fontSize = 12.sp)
                    }
                }

                Button(
                    onClick = {
                        if (connState == ConnState.CONNECTED) {
                            val target = nextEffect(eqCode)
                            ble.setEffect(target)
                            eqCode = target
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Icon(Icons.Filled.Equalizer, contentDescription = "Режим эквалайзера")
                        Text(if (eqCode == null) "EQ" else eqName(eqCode), fontSize = 12.sp)
                    }
                }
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
