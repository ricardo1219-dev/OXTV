package com.znyh.muti.ox.tv.network

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.Subscription

class RequestRules(private val subscription: Subscription?) {
    fun headers(host: String, site: Site?, explicit: Map<String, String>): Map<String, String> {
        val values = linkedMapOf<String, Pair<String, String>>()
        fun merge(headers: Map<String, String>) {
            for ((name, value) in headers) values[name.lowercase()] = name to value
        }
        subscription?.headers.orEmpty().filter { entry -> entry.hosts.any { matches(host, it) } }
            .forEach { merge(it.headers) }
        merge(site?.headers.orEmpty())
        merge(explicit)
        return values.values.toMap()
    }

    fun hostAddresses(host: String): List<String> = subscription?.hosts.orEmpty().mapNotNull { entry ->
        val parts = entry.trim().split(Regex("\\s*=\\s*|\\s+"), limit = 2)
        if (parts.size != 2) return@mapNotNull null
        when {
            matches(host, parts[0]) -> parts[1]
            parts[1].equals(host, true) -> parts[0]
            else -> null
        }
    }

    fun proxy(host: String): List<String> = subscription?.proxies.orEmpty()
        .firstOrNull { item -> item.hosts.any { matches(host, it) } }?.urls.orEmpty()

    fun dnsEndpoints(): List<String> = subscription?.dnsEndpoints.orEmpty()

    private fun matches(host: String, pattern: String): Boolean {
        val rule = pattern.trim().lowercase().removePrefix("*.")
        val name = host.lowercase()
        return rule == "*" || name == rule || name.endsWith(".$rule")
    }
}
