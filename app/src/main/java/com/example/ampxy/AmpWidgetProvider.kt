package com.example.ampxy

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.edit

class AmpWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        Log.d(TAG, "onUpdate ids=${appWidgetIds.size}")
        updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "onReceive action=${intent.action}")
        when (intent.action) {
            ACTION_BAR_TAP -> handleTap(context, intent.getIntExtra(EXTRA_SIDE, SIDE_CENTER))
            else -> super.onReceive(context, intent)
        }
    }

    private fun handleTap(context: Context, side: Int) {
        val prefs = context.getSharedPreferences(AmpBleService.PREFS, Context.MODE_PRIVATE)

        if (side == SIDE_CENTER) {
            if (armed) {
                // Подтверждение в синем окне — переключаем вход
                disarm()
                val input = (prefs.getInt(AmpBleService.KEY_INPUT, 0) + 1) %
                        AmpBleService.INPUT_COUNT
                prefs.edit { putInt(AmpBleService.KEY_INPUT, input) }
                val inputNum = input + 1
                Log.d(TAG, "подтверждение → вход $inputNum")
                updateAll(context)
                startService(context) { action = AmpBleService.ACTION_NEXT_INPUT }
            } else {
                arm(context)
            }
        } else {
            // Края — мгновенная громкость, без всяких окон ожидания
            val vol = (prefs.getInt(AmpBleService.KEY_VOL, 15) +
                    (if (side == SIDE_LEFT) -1 else 1))
                .coerceIn(0, AmpBleService.MAX_VOL)
            prefs.edit { putInt(AmpBleService.KEY_VOL, vol) }
            Log.d(TAG, "тап side=$side → vol=$vol")
            updateAll(context)
            startService(context) {
                action = AmpBleService.ACTION_SET_VOL
                putExtra(AmpBleService.EXTRA_VOL, vol)
            }
        }
    }

    private fun arm(context: Context) {
        armed = true
        Log.d(TAG, "центр взведён, окно ${ARM_MS} мс")
        val r = Runnable {
            if (armed) {
                armed = false
                disarmRunnable = null
                Log.d(TAG, "окно истекло — отмена")
                updateAll(context)
            }
        }
        disarmRunnable = r
        handler.postDelayed(r, ARM_MS)
        updateAll(context)
    }

    private fun disarm() {
        armed = false
        disarmRunnable?.let { handler.removeCallbacks(it) }
        disarmRunnable = null
    }

    private fun startService(context: Context, configure: Intent.() -> Unit) {
        try {
            context.startForegroundService(
                Intent(context, AmpBleService::class.java).apply(configure)
            )
        } catch (e: Exception) {
            // на некоторых оболочках старт сервиса из фона режется —
            // состояние в prefs всё равно сохранено
            Log.w(TAG, "Сервис не стартовал: ${e.message}")
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val ids = AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, AmpWidgetProvider::class.java))
        if (ids.isEmpty()) {
            disarm()
            context.stopService(Intent(context, AmpBleService::class.java))
        }
    }

    companion object {
        private const val TAG = "AmpWidget"

        const val ACTION_BAR_TAP = "com.example.ampxy.BAR_TAP"
        const val EXTRA_SIDE = "side"
        const val SIDE_LEFT = 0
        const val SIDE_CENTER = 1
        const val SIDE_RIGHT = 2

        // Окно подтверждения смены входа
        const val ARM_MS = 2000L

        // Состояние тапов живёт в companion: ресивер пересоздаётся на каждый
        // броадкаст, а процесс между соседними тапами не умирает.
        private var armed = false
        private var disarmRunnable: Runnable? = null
        private val handler = Handler(Looper.getMainLooper())

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, AmpWidgetProvider::class.java))
            if (ids.isEmpty()) return

            val prefs = context.getSharedPreferences(AmpBleService.PREFS, Context.MODE_PRIVATE)
            val vol = prefs.getInt(AmpBleService.KEY_VOL, 15).coerceIn(0, AmpBleService.MAX_VOL)
            val input = prefs.getInt(AmpBleService.KEY_INPUT, 0)
            val inputLabel = if (input == 0) "BT" else "AUX"

            val rv = RemoteViews(context.packageName, R.layout.widget_amp)
            rv.setProgressBar(R.id.volBar, AmpBleService.MAX_VOL, vol, false)
            rv.setViewVisibility(
                R.id.armOverlay,
                if (armed) View.VISIBLE else View.GONE
            )
            rv.setTextViewText(
                R.id.tvInput,
                if (armed) "Ещё тап — смена входа" else inputLabel
            )
            rv.setOnClickPendingIntent(R.id.zoneLeft, pendingTap(context, SIDE_LEFT))
            rv.setOnClickPendingIntent(R.id.zoneCenter, pendingTap(context, SIDE_CENTER))
            rv.setOnClickPendingIntent(R.id.zoneRight, pendingTap(context, SIDE_RIGHT))
            manager.updateAppWidget(ids, rv)
        }

        private fun pendingTap(context: Context, side: Int): PendingIntent {
            val intent = Intent(context, AmpWidgetProvider::class.java).apply {
                action = ACTION_BAR_TAP
                putExtra(EXTRA_SIDE, side)
            }
            return PendingIntent.getBroadcast(
                context, side, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
