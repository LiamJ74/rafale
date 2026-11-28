package com.liam.rafale

import android.app.Application

class RafaleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifier.channels(this)
        Downloads.init(this)
    }
}
