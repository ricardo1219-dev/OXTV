package com.znyh.muti.ox.tv.site

import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

object CmsXml {
    fun parse(payload: String): Catalog {
        if (payload.isBlank()) return Catalog(emptyList(), null)
        val builder = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            isXIncludeAware = false
        }.newDocumentBuilder()
        builder.setErrorHandler(object : DefaultHandler() {
            override fun error(e: SAXParseException) { throw e }
            override fun fatalError(e: SAXParseException) { throw e }
        })
        val root = builder.parse(InputSource(StringReader(payload.trim().removePrefix("\uFEFF")))).documentElement
        val list = root.child("list")
        val items = list?.children.orEmpty().filter { it.tagName == "video" }.mapNotNull { video ->
            val id = video.text("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val lines = video.child("dl")?.children.orEmpty().filter { it.tagName == "dd" }.mapNotNull { line ->
                val episodes = SiteResponse.episodes(line.textContent.trim())
                if (episodes.isEmpty()) null else PlayLine(line.getAttribute("flag"), episodes)
            }
            Title(id, video.text("name"), video.text("des"), video.text("year"), lines,
                posterUrl = video.text("pic"), remarks = video.text("note"), type = video.text("type"))
        }
        val categories = root.child("class")?.children.orEmpty().filter { it.tagName == "ty" }.map {
            Category(it.getAttribute("id"), it.textContent.trim())
        }
        return Catalog(items, list?.getAttribute("pagecount")?.toIntOrNull(), categories)
    }

    private val Element.children: List<Element>
        get() = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun Element.child(name: String): Element? = children.firstOrNull { it.tagName == name }

    private fun Element.text(name: String): String = child(name)?.textContent.orEmpty().trim()
}
