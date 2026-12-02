package com.tvsdash.app

import android.app.Application
import com.tvsdash.app.logging.AppLogger

class NavigatorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
    }
}
