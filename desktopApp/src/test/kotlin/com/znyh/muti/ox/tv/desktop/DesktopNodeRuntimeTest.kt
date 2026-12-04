package com.znyh.muti.ox.tv.desktop

import com.sun.net.httpserver.HttpServer
import com.znyh.muti.ox.tv.desktop.nodejs.NodeBundle
import com.znyh.muti.ox.tv.search.ImportInput
import com.znyh.muti.ox.tv.search.Playback
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopNodeRuntimeTest {
    @Test
    fun removingTheNodeBundleKeepsDataReachedByASymbolicLink() {
        val root = Files.createTempDirectory("oxtv-node-cleanup").toFile()
        try {
            writeBundle(root)
            val persisted = root.resolve("persisted").apply { mkdir() }.resolve("profile.json")
            persisted.writeText("{}")
            val source = root.resolve("index.js.md5").toURI().toASCIIString()
            NodeBundle.prepare(root.resolve("cache"), source, DesktopNetwork()).use { bundle ->
                Files.createSymbolicLink(bundle.directory.resolve("shared").toPath(), persisted.parentFile.toPath())
            }
            assertEquals("{}", persisted.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun importsSignedLocalAndRemoteBundlesAndUsesTheSameNodeServiceForPlayback(): Unit = runBlocking {
        val root = Files.createTempDirectory("oxtv-node-test").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val files = setOf("index.js", "index.js.md5", "index.config.js", "index.config.js.md5", "index.manifest.json")
        server.createContext("/bundle/") { exchange ->
            exchange.use {
                val name = it.requestURI.path.substringAfterLast('/')
                val file = root.resolve(name).takeIf { name in files && it.isFile }
                if (file == null || it.requestURI.rawQuery != "sig=a%2Bb") {
                    it.sendResponseHeaders(404, -1)
                    return@use
                }
                val bytes = file.readBytes()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            writeBundle(root)
            DesktopServices(root.resolve("host"), settings).use { services ->
                val local = services.import(ImportInput.File(root.resolve("index.js.md5").toURI().toASCIIString()))
                assertTrue(local.subscription.sites.single().isNode)
                assertEquals("node:/spider/fixture/3/?route=ok", local.subscription.sites.single().api)

                val base = "http://127.0.0.1:${server.address.port}/bundle/index.js.md5?sig=a%2Bb"
                val remote = services.import(ImportInput.Url(base))
                val site = remote.subscription.sites.single()
                assertEquals(ImportInput.Url(base), services.savedSubscriptions().active?.input)
                assertEquals("Node 推荐", remote.client.home(site).items.single().name)
                assertEquals("movie", remote.client.category(site, "movie", 2, mapOf("year" to "2026")).items.single().id)
                assertEquals("Node 仙逆 2", remote.client.search(site, "仙逆", true, 2).items.single().name)
                val line = remote.client.detail(site, "42").lines.single()
                val media = remote.client.playback(site, line.flag, line.episodes.single().id, emptyList())
                val relay = services.prepareMedia(Playback(media, site)).url
                OkHttpClient().newCall(Request.Builder().url(relay).header("Range", "bytes=1-2").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 1-2/4", it.header("Content-Range"))
                    assertEquals("12", it.body.string())
                }
                val legacy = remote.client.playback(site, line.flag, "legacy", emptyList())
                assertTrue(legacy.url.startsWith("http://127.0.0.1:") && ":9978/" !in legacy.url)

                val script = root.resolve("index.config.js")
                val original = script.readText()
                script.appendText("\n// modified")
                val invalid = assertFailsWith<IllegalArgumentException> { services.import(ImportInput.Url(base)) }
                assertTrue(invalid.message.orEmpty().contains("MD5"))
                script.writeText(original)
                root.resolve("index.manifest.json").delete()
                val unsigned = assertFailsWith<IllegalArgumentException> { services.import(ImportInput.Url(base)) }
                assertTrue(unsigned.message.orEmpty().contains("签名清单"))
                assertEquals("Node 推荐", remote.client.home(site).items.single().name)
            }
        } finally {
            server.stop(0)
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    private fun writeBundle(root: File) {
        val config = """module.exports = {label:'Node'};"""
        val index = """
            const http = require('node:http');
            const message = (action, opt = {}) => new Promise((resolve, reject) => {
                const request = http.request({hostname:'127.0.0.1', port:catDartServerPort(), path:'/msg',
                    method:'POST', headers:{'Content-Type':'application/json'}}, response => {
                    let body = '';
                    response.on('data', data => body += data);
                    response.on('end', () => {
                        if (response.statusCode === 200) resolve(JSON.parse(body));
                        else reject(Error('Unexpected callback status ' + response.statusCode));
                    });
                });
                request.on('error', reject);
                request.end(JSON.stringify({action,opt}));
            });
            module.exports = {async start(config) {
                if (process.env.CATVOD_DISABLE_AUTOSTART !== '1') throw Error('bootstrap required');
                const profile = await message('queryProfile');
                if (!(await message('saveProfile', {count:(profile.count || 0) + 1})).success) throw Error('profile');
                let extend;
                catServerFactory(async (req, res) => {
                    const url = new URL(req.url, 'http://127.0.0.1');
                    const send = value => res.end(JSON.stringify(value));
                    const error = code => { res.statusCode = code; res.end(); };
                    if (url.pathname === '/config' && req.method === 'GET') {
                        return send({data:{video:{sites:[
                            {key:'nodejs_fixture', name:config.label, api:'/spider/fixture/3/?route=ok', ext:'profile'},
                            {key:'disabled', name:'Disabled', enable: false}
                        ]}}});
                    }
                    if (url.searchParams.get('route') !== 'ok') return error(400);
                    if (req.method === 'GET' && url.pathname.endsWith('/proxy')) {
                        if (req.headers.range !== 'bytes=1-2' || url.searchParams.get('id') !== 'opaque') return error(400);
                        res.writeHead(206, {'Content-Type':'video/mp4','Content-Range':'bytes 1-2/4','Content-Length':2});
                        return res.end('12');
                    }
                    const buffers = [];
                    for await (const chunk of req) buffers.push(chunk);
                    const body = JSON.parse(Buffer.concat(buffers).toString() || '{}');
                    const ok = (vod_id, vod_name) => ({list:[{vod_id, vod_name}]});
                    switch (url.pathname.split('/').at(-1)) {
                        case 'init':
                            if (body.ext !== body.extend || body.ext !== 'profile' || extend) return error(400);
                            extend = body.ext;
                            return send({});
                        case 'home': return send({class:[{id:'movie',name:'电影'}]});
                        case 'homeVideo': return send(ok('42', config.label + ' 推荐'));
                        case 'category':
                            if (body.page !== '2' || body.filters.year !== '2026') return error(400);
                            return send(ok(body.id, config.label));
                        case 'search':
                            if (!extend || !body.quick) return error(400);
                            return send(ok('42', config.label + ' ' + body.wd + ' ' + body.page));
                        case 'detail': return send({list:[{vod_id:body.id, vod_name:config.label,
                            vod_play_from:'line',vod_play_url:'正片${'$'}opaque'}]});
                        case 'play':
                            if ((await message('getPlayInfo')).id !== body.id) return error(400);
                            return send({url:body.id === 'legacy' ? 'http://127.0.0.1:9978/media' :
                                'proxy://?id=' + encodeURIComponent(body.id)});
                        default: return error(404);
                    }
                }).listen(9978);
            }};
        """.trimIndent()
        val indexBytes = index.encodeToByteArray()
        val configBytes = config.encodeToByteArray()
        root.resolve("index.js").writeBytes(indexBytes)
        root.resolve("index.config.js").writeBytes(configBytes)
        root.resolve("index.js.md5").writeText(digest("MD5", indexBytes))
        root.resolve("index.config.js.md5").writeText(digest("MD5", configBytes))
        val indexSha = digest("SHA-256", indexBytes)
        val configSha = digest("SHA-256", configBytes)
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keys.private)
        signer.update("catvod-node-bundle-v1\n$indexSha\n$configSha\n".encodeToByteArray())
        val key = Base64.getEncoder().encodeToString(keys.public.encoded)
        val signature = Base64.getEncoder().encodeToString(signer.sign())
        root.resolve("index.manifest.json").writeText("""{"version":1,"algorithm":"SHA256withRSA",
            "indexSha256":"$indexSha","configSha256":"$configSha","publicKey":"$key","signature":"$signature"}""")
    }

    private fun digest(method: String, bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance(method).digest(bytes))
}
