package com.github.catvod

import android.app.ActivityThread
import android.content.Context

object Runtime {
    @Volatile private var application: Context? = null

    @JvmStatic fun set(context: Context) {
        application = context
    }

    @JvmStatic fun context(): Context = ActivityThread.currentApplication() ?: checkNotNull(application)
}
