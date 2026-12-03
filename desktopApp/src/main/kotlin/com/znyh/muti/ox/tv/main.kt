package com.znyh.muti.ox.tv

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "OXTV",
    ) {
        App()
    }
}
