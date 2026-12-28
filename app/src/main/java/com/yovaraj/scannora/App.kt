package com.yovaraj.scannora

import android.app.Application
import com.yovaraj.scannora.data.Prefs
import com.yovaraj.scannora.data.Signs
import com.yovaraj.scannora.data.Store

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Signs.init(this)
        Store.init(this)
    }
}
