package com.example.ampxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

class AmpBleService : Service() {

    private val ble by lazy { BleHub.obtain() }

    override fun onCreate() {
        super.onCreate()
        startForegroundWithType()
        connectIfNeeded()
    }

    private fun connectIfNeeded() {
        if (BleHub.isReady) {
            Log.d(TAG, "Соединение уже активно — использую его")
            return
        }
        val addr = getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
            .getString(APP_LAST_ADDR, null)
        if (addr == null) {
            Log.w(TAG, "Нет сохранённого адреса — запустите приложение")
            return
        }
        try {
            val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
            val device = adapter?.getRemoteDevice(addr)
            if (device == null) {
                Log.w(TAG, "Адаптер недоступен")
                return
            }
            Log.d(TAG, "Подключаюсь к $addr")
            ble.connect(this, device)
        } catch (e: Exception) {
            Log.w(TAG, "Подключение не удалось: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SET_VOL -> {
                val vol = intent.getIntExtra(EXTRA_VOL, -1)
                if (vol in 0..MAX_VOL) {
                    prefs().edit().putInt(KEY_VOL, vol).apply()
                    AmpWidgetProvider.updateAll(this)
                    if (BleHub.isReady) {
                        ble.setVolume(vol)
                    } else {
                        Log.w(TAG, "SET_VOL vol=$vol пропущен: нет соединения, подключаюсь")
                        connectIfNeeded()
                    }
                }
            }
            ACTION_NEXT_INPUT -> {
                if (BleHub.isReady) {
                    // Виджет циклит индекс 0↔1; шлём команду для нового входа
                    if (prefs().getInt(KEY_INPUT, 0) == 0) ble.inputPrev() else ble.inputNext()
                } else {
                    Log.w(TAG, "NEXT_INPUT пропущен: нет соединения, подключаюсь")
                    connectIfNeeded()
                }
            }
            else -> connectIfNeeded()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        ble.disconnect()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun startForegroundWithType() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AmpXY связь", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AmpXY")
            .setContentText("Соединение активно")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            // На API 26–28 типа ещё нет — обычный startForeground
            startForeground(NOTIF_ID, notification)
        }
    }

    companion object {
        private const val TAG = "AmpBleService"
        private const val CHANNEL_ID = "ampxy_ble"
        private const val NOTIF_ID = 1

        // Хранилище состояния виджета (vol/input) — его читает провайдер
        const val PREFS = "amp"
        const val KEY_VOL = "vol"
        const val KEY_INPUT = "input"
        const val MAX_VOL = 30
        const val INPUT_COUNT = 2

        // Хранилище приложения с адресом усилителя — как в MainActivity
        private const val APP_PREFS = "ampxy"
        private const val APP_LAST_ADDR = "last_addr"

        const val ACTION_SET_VOL = "com.example.ampxy.SET_VOL"
        const val ACTION_NEXT_INPUT = "com.example.ampxy.NEXT_INPUT"
        const val EXTRA_VOL = "vol"
    }
}
