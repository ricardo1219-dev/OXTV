package com.znyh.muti.ox.tv

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform
