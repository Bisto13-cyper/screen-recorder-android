package com.bisto.screenrecorder

import android.app.Application
import com.bisto.screenrecorder.core.CrashLog

/** Installs the on-device crash/error log as early as possible. */
class RecorderApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.init(this)
    }
}
