package com.musechat.app

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ThemeStore.apply(this)
    }
}
