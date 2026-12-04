package com.github.catvod

import android.app.ActivityThread
import okhttp3.HttpUrl.Companion.toHttpUrl

object Proxy {
    @JvmStatic fun getPort(): Int = ActivityThread.currentApplication()?.spiderProxyUrl?.toHttpUrl()?.port ?: -1

    @JvmStatic fun getUrl(local: Boolean): String =
        checkNotNull(ActivityThread.currentApplication()?.spiderProxyUrl) { "当前蜘蛛没有媒体中继" }
}
