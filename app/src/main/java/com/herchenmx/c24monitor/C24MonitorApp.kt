package com.herchenmx.c24monitor

import android.app.Application
import androidx.work.Configuration

class C24MonitorApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setMinimumLoggingLevel(android.util.Log.INFO).build()
}
