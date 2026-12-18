package com.example.artcompat.xml.stream

import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.nio.charset.StandardCharsets
import javax.xml.namespace.NamespaceContext
import javax.xml.namespace.QName
import javax.xml.transform.Result

interface Location {
    fun getLineNumber(): Int
    fun getColumnNumber(): Int
    fun getCharacterOffset(): Int
    fun getPublicId(): String?
    fun getSystemId(): String?
}

interface XMLStreamConstants {
    companion object {
        const val START_ELEMENT = 1
        const val END_ELEMENT = 2
        const val PROCESSING_INSTRUCTION = 3
        const val CHARACTERS = 4
        const val COMMENT = 5
        const val SPACE = 6
        const val START_DOCUMENT = 7
        const val END_DOCUMENT = 8
        const val ENTITY_REFERENCE = 9
        const val ATTRIBUTE = 10
        const val DTD = 11
        const val CDATA = 12
        const val NAMESPACE = 13
        const val NOTATION_DECLARATION = 14
        const val ENTITY_DECLARATION = 15
    }
}

open class XMLStreamException : Exception {
    @JvmField
    var nested: Throwable? = null

    @JvmField
    var location: Location? = null

    constructor() : super()
    constructor(msg: String?) : super(msg)
    constructor(th: Throwable?) : super(th) {
        nested = th
    }

    constructor(msg: String?, th: Throwable?) : super(msg, th) {
        nested = th
    }

    constructor(msg: String?, location: Location?, th: Throwable?) : super(msg, th) {
        this.location = location
        nested = th
    }

    constructor(msg: String?, location: Location?) : super(msg) {
        this.location = location
    }

    fun getNestedException(): Throwable? = nested
    fun getLocation(): Location? = location
}

interface XMLReporter {
    @Throws(XMLStreamException::class)
    fun report(message: String?, errorType: String?, relatedInformation: Any?, location: Location?)
}

interface XMLResolver {
    @Throws(XMLStreamException::class)
    fun resolveEntity(
        publicID: String?,
        systemID: String?,
        baseURI: String?,
        namespace: String?
    ): Any?
}

interface XMLStreamReader : XMLStreamConstants {
    @Throws(IllegalArgumentException::class)
    fun getProperty(name: String?): Any?

    @Throws(XMLStreamException::class)
    fun next(): Int

    @Throws(XMLStreamException::class)
    fun require(type: Int, namespaceURI: String?, localName: String?)

    @Throws(XMLStreamException::class)
    fun getElementText(): String?

    @Throws(XMLStreamException::class)
    fun nextTag(): Int

    @Throws(XMLStreamException::class)
    fun hasNext(): Boolean

    @Throws(XMLStreamException::class)
    fun close()

    fun getNamespaceURI(prefix: String?): String?
    fun isStartElement(): Boolean
    fun isEndElement(): Boolean
    fun isCharacters(): Boolean
    fun isWhiteSpace(): Boolean
    fun getAttributeValue(namespaceURI: String?, localName: String?): String?
    fun getAttributeCount(): Int
    fun getAttributeName(index: Int): QName?
    fun getAttributeNamespace(index: Int): String?
    fun getAttributeLocalName(index: Int): String?
    fun getAttributePrefix(index: Int): String?
    fun getAttributeType(index: Int): String?
    fun getAttributeValue(index: Int): String?
    fun isAttributeSpecified(index: Int): Boolean
    fun getNamespaceCount(): Int
    fun getNamespacePrefix(index: Int): String?
    fun getNamespaceURI(index: Int): String?
    fun getNamespaceContext(): NamespaceContext?
    fun getEventType(): Int
    fun getText(): String?
    fun getTextCharacters(): CharArray?

    @Throws(XMLStreamException::class)
    fun getTextCharacters(sourceStart: Int, target: CharArray?, targetStart: Int, length: Int): Int

    fun getTextStart(): Int
    fun getTextLength(): Int
    fun getEncoding(): String?
    fun hasText(): Boolean
    fun getLocation(): Location?
    fun getName(): QName?
    fun getLocalName(): String?
    fun hasName(): Boolean
    fun getNamespaceURI(): String?
    fun getPrefix(): String?
    fun getVersion(): String?
    fun isStandalone(): Boolean
    fun standaloneSet(): Boolean
    fun getCharacterEncodingScheme(): String?
    fun getPITarget(): String?
    fun getPIData(): String?
}

interface XMLStreamWriter {
    @Throws(XMLStreamException::class)
    fun writeStartElement(localName: String?)

    @Throws(XMLStreamException::class)
    fun writeStartElement(namespaceURI: String?, localName: String?)

    @Throws(XMLStreamException::class)
    fun writeStartElement(prefix: String?, localName: String?, namespaceURI: String?)

    @Throws(XMLStreamException::class)
    fun writeEmptyElement(namespaceURI: String?, localName: String?)

    @Throws(XMLStreamException::class)
    fun writeEmptyElement(prefix: String?, localName: String?, namespaceURI: String?)

    @Throws(XMLStreamException::class)
    fun writeEmptyElement(localName: String?)

    @Throws(XMLStreamException::class)
    fun writeEndElement()

    @Throws(XMLStreamException::class)
    fun writeEndDocument()

    @Throws(XMLStreamException::class)
    fun close()

    @Throws(XMLStreamException::class)
    fun flush()

    @Throws(XMLStreamException::class)
    fun writeAttribute(localName: String?, value: String?)

    @Throws(XMLStreamException::class)
    fun writeAttribute(prefix: String?, namespaceURI: String?, localName: String?, value: String?)

    @Throws(XMLStreamException::class)
    fun writeAttribute(namespaceURI: String?, localName: String?, value: String?)

    @Throws(XMLStreamException::class)
    fun writeNamespace(prefix: String?, namespaceURI: String?)

    @Throws(XMLStreamException::class)
    fun writeDefaultNamespace(namespaceURI: String?)

    @Throws(XMLStreamException::class)
    fun writeComment(data: String?)

    @Throws(XMLStreamException::class)
    fun writeProcessingInstruction(target: String?)

    @Throws(XMLStreamException::class)
    fun writeProcessingInstruction(target: String?, data: String?)

    @Throws(XMLStreamException::class)
    fun writeCData(data: String?)

    @Throws(XMLStreamException::class)
    fun writeDTD(dtd: String?)

    @Throws(XMLStreamException::class)
    fun writeEntityRef(name: String?)

    @Throws(XMLStreamException::class)
    fun writeStartDocument()

    @Throws(XMLStreamException::class)
    fun writeStartDocument(version: String?)

    @Throws(XMLStreamException::class)
    fun writeStartDocument(encoding: String?, version: String?)

    @Throws(XMLStreamException::class)
    fun writeCharacters(text: String?)

    @Throws(XMLStreamException::class)
    fun writeCharacters(text: CharArray?, start: Int, len: Int)

    @Throws(XMLStreamException::class)
    fun getPrefix(uri: String?): String?

    @Throws(XMLStreamException::class)
    fun setPrefix(prefix: String?, uri: String?)

    @Throws(XMLStreamException::class)
    fun setDefaultNamespace(uri: String?)

    @Throws(XMLStreamException::class)
    fun setNamespaceContext(context: NamespaceContext?)

    fun getNamespaceContext(): NamespaceContext?

    @Throws(IllegalArgumentException::class)
    fun getProperty(name: String?): Any?
}

abstract class XMLOutputFactory {
    companion object {
        const val IS_REPAIRING_NAMESPACES = "javax.xml.stream.isRepairingNamespaces"

        @JvmStatic
        fun newInstance(): XMLOutputFactory = SimpleXmlOutputFactory()

        @JvmStatic
        fun newFactory(): XMLOutputFactory = SimpleXmlOutputFactory()

        @JvmStatic
        fun newDefaultFactory(): XMLOutputFactory = SimpleXmlOutputFactory()
    }

    @Throws(XMLStreamException::class)
    abstract fun createXMLStreamWriter(stream: Writer): XMLStreamWriter

    @Throws(XMLStreamException::class)
    abstract fun createXMLStreamWriter(stream: OutputStream): XMLStreamWriter

    @Throws(XMLStreamException::class)
    abstract fun createXMLStreamWriter(stream: OutputStream, encoding: String): XMLStreamWriter

    @Throws(XMLStreamException::class)
    abstract fun createXMLStreamWriter(result: Result): XMLStreamWriter

    abstract fun setProperty(name: String, value: Any?)
    abstract fun getProperty(name: String): Any?
    abstract fun isPropertySupported(name: String): Boolean
}

private class SimpleXmlOutputFactory : XMLOutputFactory() {
    private val props = mutableMapOf<String, Any?>()

    override fun createXMLStreamWriter(stream: Writer): XMLStreamWriter = SimpleXmlStreamWriter(stream)

    override fun createXMLStreamWriter(stream: OutputStream): XMLStreamWriter =
        SimpleXmlStreamWriter(OutputStreamWriter(stream, StandardCharsets.UTF_8))

    override fun createXMLStreamWriter(stream: OutputStream, encoding: String): XMLStreamWriter =
        SimpleXmlStreamWriter(OutputStreamWriter(stream, encoding))

    override fun createXMLStreamWriter(result: Result): XMLStreamWriter =
        throw XMLStreamException("Result output not supported")

    override fun setProperty(name: String, value: Any?) {
        props[name] = value
    }

    override fun getProperty(name: String): Any? = props[name]
    override fun isPropertySupported(name: String): Boolean = false
}

private class SimpleXmlStreamWriter(private val writer: Writer) : XMLStreamWriter {
    private val elements = ArrayDeque<String>()
    private var openTag = false
    private val prefixes = mutableMapOf<String, String>()
    private var nsContext: NamespaceContext? = null

    private fun closeOpenTagIfNeeded() {
        if (openTag) {
            writer.write(">")
            openTag = false
        }
    }

    private fun escape(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    override fun writeStartElement(localName: String?) {
        closeOpenTagIfNeeded()
        val tag = localName ?: "element"
        elements.addLast(tag)
        writer.write("<$tag")
        openTag = true
    }

    override fun writeStartElement(namespaceURI: String?, localName: String?) =
        writeStartElement(localName)

    override fun writeStartElement(prefix: String?, localName: String?, namespaceURI: String?) =
        writeStartElement(if (prefix.isNullOrEmpty()) localName else "$prefix:$localName")

    override fun writeEmptyElement(namespaceURI: String?, localName: String?) =
        writeEmptyElement(localName)

    override fun writeEmptyElement(prefix: String?, localName: String?, namespaceURI: String?) =
        writeEmptyElement(if (prefix.isNullOrEmpty()) localName else "$prefix:$localName")

    override fun writeEmptyElement(localName: String?) {
        closeOpenTagIfNeeded()
        writer.write("<${localName ?: "element"}/>")
    }

    override fun writeEndElement() {
        val tag = elements.removeLastOrNull() ?: return
        if (openTag) {
            writer.write("/>")
            openTag = false
        } else {
            writer.write("</$tag>")
        }
    }

    override fun writeEndDocument() {
        while (elements.isNotEmpty()) writeEndElement()
    }

    override fun close() {
        flush()
    }

    override fun flush() {
        writer.flush()
    }

    override fun writeAttribute(localName: String?, value: String?) {
        if (openTag && !localName.isNullOrEmpty()) {
            writer.write(" $localName=\"${escape(value.orEmpty())}\"")
        }
    }

    override fun writeAttribute(prefix: String?, namespaceURI: String?, localName: String?, value: String?) =
        writeAttribute(if (prefix.isNullOrEmpty()) localName else "$prefix:$localName", value)

    override fun writeAttribute(namespaceURI: String?, localName: String?, value: String?) =
        writeAttribute(localName, value)

    override fun writeNamespace(prefix: String?, namespaceURI: String?) {
        if (!prefix.isNullOrEmpty()) {
            writeAttribute("xmlns:$prefix", namespaceURI)
        } else {
            writeDefaultNamespace(namespaceURI)
        }
    }

    override fun writeDefaultNamespace(namespaceURI: String?) {
        writeAttribute("xmlns", namespaceURI)
    }

    override fun writeComment(data: String?) {
        closeOpenTagIfNeeded()
        writer.write("<!--${data.orEmpty()}-->")
    }

    override fun writeProcessingInstruction(target: String?) {
        closeOpenTagIfNeeded()
        writer.write("<?${target.orEmpty()}?>")
    }

    override fun writeProcessingInstruction(target: String?, data: String?) {
        closeOpenTagIfNeeded()
        writer.write("<?${target.orEmpty()} ${data.orEmpty()}?>")
    }

    override fun writeCData(data: String?) {
        closeOpenTagIfNeeded()
        writer.write("<![CDATA[${data.orEmpty()}]]>")
    }

    override fun writeDTD(dtd: String?) {
        closeOpenTagIfNeeded()
        writer.write(dtd.orEmpty())
    }

    override fun writeEntityRef(name: String?) {
        closeOpenTagIfNeeded()
        writer.write("&${name.orEmpty()};")
    }

    override fun writeStartDocument() = writeStartDocument("UTF-8", "1.0")
    override fun writeStartDocument(version: String?) = writeStartDocument("UTF-8", version)
    override fun writeStartDocument(encoding: String?, version: String?) {
        writer.write("<?xml version=\"${version ?: "1.0"}\" encoding=\"${encoding ?: "UTF-8"}\"?>")
    }

    override fun writeCharacters(text: String?) {
        closeOpenTagIfNeeded()
        writer.write(escape(text.orEmpty()))
    }

    override fun writeCharacters(text: CharArray?, start: Int, len: Int) {
        if (text != null && len > 0) {
            writeCharacters(String(text, start, len))
        }
    }

    override fun getPrefix(uri: String?): String? = uri?.let { prefixes[it] }
    override fun setPrefix(prefix: String?, uri: String?) {
        if (prefix != null && uri != null) prefixes[uri] = prefix
    }

    override fun setDefaultNamespace(uri: String?) {}
    override fun setNamespaceContext(context: NamespaceContext?) {
        nsContext = context
    }

    override fun getNamespaceContext(): NamespaceContext? = nsContext
    override fun getProperty(name: String?): Any? = null
}
