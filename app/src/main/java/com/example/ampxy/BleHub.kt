package com.example.ampxy

import android.os.Handler
import android.os.Looper

object BleHub {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var controller: BleController? = null

    fun obtain(): BleController = controller ?: synchronized(lock) {
        controller ?: BleController(mainHandler).also { controller = it }
    }

    val isReady: Boolean
        get() = controller?.isReady == true
}
