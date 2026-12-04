package com.znyh.muti.ox.tv.desktop

import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.network.RequestRules
import com.sun.net.httpserver.HttpServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DesktopNetworkTest {
    @Test
    fun skipsUnusableAnswersAndKeepsUsableAddressesFromTheNextResolver() {
        val ip = InetAddress.getByName("203.0.113.10")
        val addresses = lookupDesktopDns("source.test", RequestRules(null), listOf(
            Dns { listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1")) },
            Dns { listOf(InetAddress.getByName("0.0.0.0"), ip) },
        ), Dns { error("No system lookup is needed") })

        assertEquals(listOf(ip), addresses)
    }

    @Test
    fun blocksAnUnexpectedLoopbackConnectionAndPreservesExplicitLocalRoutes() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                hits.incrementAndGet()
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        try {
            val config = SubscriptionParser.parse(
                """{"hosts":["configured.test=127.0.0.1"],"sites":[{"key":"test","api":"https://fixture.test/api"}]}""",
            )
            val dns = Dns { lookupDesktopDns(it, RequestRules(config), listOf(Dns { listOf(loopback) }), Dns { listOf(loopback) }) }
            val client = OkHttpClient.Builder().dns(dns).build()
            fun request(host: String) = Request.Builder().url("http://$host:${server.address.port}/").build()

            assertFailsWith<UnknownHostException> { client.newCall(request("unexpected.test")).execute().close() }
            assertEquals(0, hits.get())
            for (host in listOf("configured.test", "localhost", "127.0.0.1")) {
                client.newCall(request(host)).execute().use { assertEquals(204, it.code) }
            }
            assertEquals(3, hits.get())
        } finally {
            server.stop(0)
        }
    }
}
