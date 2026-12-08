package com.mugshot.manager

import android.app.Application

class ManagerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: ManagerApp
            private set
    }
}
