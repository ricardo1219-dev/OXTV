package com.znyh.muti.ox.tv.desktop

import okhttp3.HttpUrl
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

internal object DashManifest {
    fun rewrite(bytes: ByteArray, manifestUrl: HttpUrl, localUrl: (HttpUrl) -> String): ByteArray {
        val document = DocumentBuilderFactory.newDefaultInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }.newDocumentBuilder().parse(bytes.inputStream())
        val root = document.documentElement
        require(root.localName == "MPD") { "无效的 DASH 清单" }

        if (root.children.none { it.localName == "BaseURL" }) {
            val name = root.prefix?.let { "$it:BaseURL" } ?: "BaseURL"
            val base = document.createElementNS(root.namespaceURI, name)
            root.insertBefore(base, root.children.firstOrNull { it.localName != "ProgramInformation" })
        }
        rewriteUrls(root, manifestUrl, manifestUrl, localUrl, depth = 0)
        return ByteArrayOutputStream().use { output ->
            TransformerFactory.newDefaultInstance().newTransformer()
                .transform(DOMSource(document), StreamResult(output))
            output.toByteArray()
        }
    }

    private fun rewriteUrls(
        element: Element, inherited: HttpUrl, manifestUrl: HttpUrl, localUrl: (HttpUrl) -> String, depth: Int,
    ) {
        require(depth < 64) { "DASH 清单嵌套过深" }
        val children = element.children
        val bases = children.filter { it.localName == "BaseURL" }
        val urls = bases.map { base ->
            val path = base.textContent.trim()
            // A root without BaseURL needs its original directory after serving from the relay.
            val remote = if (path.isEmpty() && element === element.ownerDocument.documentElement) {
                checkNotNull(manifestUrl.resolve("."))
            } else {
                requireNotNull(inherited.resolve(path)) { "无效的 DASH BaseURL" }
            }
            base.textContent = localUrl(remote)
            remote
        }
        val active = urls.firstOrNull() ?: inherited
        for (name in urlAttributes[element.localName].orEmpty()) {
            val value = element.getAttribute(name).trim()
            // Relative templates still inherit Representation/AdaptationSet BaseURL in the player.
            if (value.startsWith('/') || uriScheme.containsMatchIn(value)) {
                val remote = requireNotNull(active.resolve(value)) { "无效的 DASH 分片地址" }
                element.setAttribute(name, localUrl(remote))
            }
        }
        for (child in children) {
            when (child.localName) {
                "BaseURL" -> Unit
                "Location" -> {
                    val remote = requireNotNull(manifestUrl.resolve(child.textContent.trim())) { "无效的 DASH 更新地址" }
                    child.textContent = localUrl(remote)
                }
                else -> rewriteUrls(child, active, manifestUrl, localUrl, depth + 1)
            }
        }
    }

    private val Element.children: List<Element>
        get() = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private val uriScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

    private val urlAttributes = mapOf(
        "SegmentTemplate" to listOf("media", "initialization", "index", "bitstreamSwitching"),
        "SegmentURL" to listOf("media", "index"),
        "Initialization" to listOf("sourceURL"),
        "RepresentationIndex" to listOf("sourceURL"),
        "BitstreamSwitching" to listOf("sourceURL"),
    )
}
