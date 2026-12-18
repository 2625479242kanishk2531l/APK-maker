package com.example.engine.build

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

class BinaryResourceCompiler {

  data class ResourceCompileResult(
    val mergedManifestXml: File,
    val binaryManifestFile: File,
    val resourcesArscFile: File,
    val rJavaFile: File,
    val compiledResFiles: Map<String, ByteArray>,
    val resourceCount: Int,
    val usedNativeAapt2: Boolean,
  )

  fun compileAndLink(
    appNamespace: String,
    applicationId: String,
    versionCode: Int,
    versionName: String,
    minSdk: Int,
    targetSdk: Int,
    manifestFiles: List<File>,
    resDirs: List<File>,
    outDir: File,
    nativeAapt2: File?,
    sdkJar: File?,
    onLog: (String) -> Unit,
  ): ResourceCompileResult {
    outDir.mkdirs()
    val mergedManifest = File(outDir, "AndroidManifest.merged.xml")
    val manifestContent =
      mergeManifests(manifestFiles, applicationId, versionCode, versionName, minSdk, targetSdk)
    mergedManifest.writeText(manifestContent)

    val collected = collectResources(resDirs)
    val rJavaFile = writeRJava(outDir, appNamespace, collected)
    val binaryManifest = File(outDir, "AndroidManifest.xml")
    val resourcesArsc = File(outDir, "resources.arsc")
    val rawEntries = collectAssetLikeResFiles(resDirs)

    if (nativeAapt2 != null && sdkJar != null) {
      val aaptOk =
        tryNativeAapt2(
          aapt2 = nativeAapt2,
          sdkJar = sdkJar,
          mergedManifest = mergedManifest,
          resDirs = resDirs,
          outDir = outDir,
          onLog = onLog,
        )
      if (aaptOk) {
        val apFile = File(outDir, "resources.ap_")
        if (apFile.exists()) {
          java.util.zip.ZipFile(apFile).use { zf ->
            zf.getEntry("AndroidManifest.xml")?.let { e ->
              binaryManifest.writeBytes(zf.getInputStream(e).readBytes())
            }
            zf.getEntry("resources.arsc")?.let { e ->
              resourcesArsc.writeBytes(zf.getInputStream(e).readBytes())
            }
            val map = linkedMapOf<String, ByteArray>()
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
              val entry = entries.nextElement()
              if (!entry.isDirectory && entry.name.startsWith("res/")) {
                map[entry.name] = zf.getInputStream(entry).readBytes()
              }
            }
            return ResourceCompileResult(
              mergedManifestXml = mergedManifest,
              binaryManifestFile = binaryManifest,
              resourcesArscFile = resourcesArsc,
              rJavaFile = rJavaFile,
              compiledResFiles = map,
              resourceCount = collected.totalCount,
              usedNativeAapt2 = true,
            )
          }
        }
      }
    }

    // Pure-Kotlin Binary XML (AXML) + resources.arsc fallback/native Android ART compiler
    val axmlBytes = compileManifestToAxml(manifestContent, collected.idLookup)
    binaryManifest.writeBytes(axmlBytes)

    val arscBytes = buildResourcesArsc(applicationId, collected)
    resourcesArsc.writeBytes(arscBytes)
    onLog(
      "Compiled binary AndroidManifest.xml (${axmlBytes.size} B) & resources.arsc (${arscBytes.size} B) via Pure-Kotlin compiler"
    )

    return ResourceCompileResult(
      mergedManifestXml = mergedManifest,
      binaryManifestFile = binaryManifest,
      resourcesArscFile = resourcesArsc,
      rJavaFile = rJavaFile,
      compiledResFiles = rawEntries,
      resourceCount = collected.totalCount,
      usedNativeAapt2 = false,
    )
  }

  private fun tryNativeAapt2(
    aapt2: File,
    sdkJar: File,
    mergedManifest: File,
    resDirs: List<File>,
    outDir: File,
    onLog: (String) -> Unit,
  ): Boolean {
    return runCatching {
        val flatZip = File(outDir, "compiled_res.zip")
        val existingDirs = resDirs.filter { it.exists() }
        if (existingDirs.isNotEmpty()) {
          val args = mutableListOf(aapt2.absolutePath, "compile", "-o", flatZip.absolutePath)
          existingDirs.forEach { dir ->
            args.add("--dir")
            args.add(dir.absolutePath)
          }
          val proc = ProcessBuilder(args).redirectErrorStream(true).start()
          val out = proc.inputStream.bufferedReader().readText()
          if (proc.waitFor() != 0) {
            onLog("Native aapt2 compile fallback: ${out.take(240)}")
            return false
          }
        }
        val apFile = File(outDir, "resources.ap_")
        val javaOut = File(outDir, "gen_r").apply { mkdirs() }
        val linkArgs =
          mutableListOf(
            aapt2.absolutePath,
            "link",
            "-o",
            apFile.absolutePath,
            "--manifest",
            mergedManifest.absolutePath,
            "-I",
            sdkJar.absolutePath,
            "--java",
            javaOut.absolutePath,
            "--auto-add-overlay",
          )
        if (flatZip.exists()) {
          linkArgs.add("-R")
          linkArgs.add(flatZip.absolutePath)
        }
        val linkProc = ProcessBuilder(linkArgs).redirectErrorStream(true).start()
        val linkOut = linkProc.inputStream.bufferedReader().readText()
        if (linkProc.waitFor() != 0) {
          onLog("Native aapt2 link fallback: ${linkOut.take(240)}")
          return false
        }
        onLog("Linked resources with native aapt2 (${aapt2.name})")
        true
      }
      .getOrElse { false }
  }

  private fun mergeManifests(
    manifestFiles: List<File>,
    applicationId: String,
    versionCode: Int,
    versionName: String,
    minSdk: Int,
    targetSdk: Int,
  ): String {
    val primary = manifestFiles.firstOrNull { it.exists() }
    val raw =
      primary?.readText()
        ?: """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="$applicationId"
            android:versionCode="$versionCode"
            android:versionName="$versionName">
            <uses-sdk android:minSdkVersion="$minSdk" android:targetSdkVersion="$targetSdk" />
            <application android:label="@string/app_name">
                <activity android:name=".MainActivity" android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>
        </manifest>
        """.trimIndent()

    var merged = raw.replace("\${applicationId}", applicationId)
    if (!merged.contains("package=")) {
      merged = merged.replace("<manifest", "<manifest package=\"$applicationId\"")
    }
    if (!merged.contains("android:versionCode")) {
      merged =
        merged.replace(
          "<manifest",
          "<manifest android:versionCode=\"$versionCode\" android:versionName=\"$versionName\"",
        )
    }
    if (!merged.contains("<uses-sdk")) {
      merged =
        merged.replace(
          "<application",
          "<uses-sdk android:minSdkVersion=\"$minSdk\" android:targetSdkVersion=\"$targetSdk\" />\n    <application",
        )
    }
    return merged
  }

  data class CollectedResources(
    val entriesByType: Map<String, List<Pair<String, String>>>,
    val idLookup: Map<String, Int>,
  ) {
    val totalCount: Int
      get() = entriesByType.values.sumOf { it.size }
  }

  private fun collectResources(resDirs: List<File>): CollectedResources {
    val byType = linkedMapOf<String, LinkedHashMap<String, String>>()
    val factory = DocumentBuilderFactory.newInstance()

    resDirs.filter { it.exists() }.forEach { dir ->
      dir.listFiles()?.forEach { sub ->
        if (sub.isDirectory && sub.name.startsWith("values")) {
          sub.listFiles { f -> f.extension == "xml" }?.forEach { xmlFile ->
            runCatching {
              val doc = factory.newDocumentBuilder().parse(xmlFile)
              val root = doc.documentElement
              val nodes = root.childNodes
              for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType == Node.ELEMENT_NODE) {
                  val el = n as Element
                  val name = el.getAttribute("name").trim()
                  if (name.isNotEmpty()) {
                    val type =
                      when (el.tagName) {
                        "string", "color", "bool", "integer", "dimen", "style" -> el.tagName
                        else -> "string"
                      }
                    byType.getOrPut(type) { linkedMapOf() }[name] = el.textContent.trim()
                  }
                }
              }
            }
          }
        } else if (sub.isDirectory) {
          val typeName = sub.name.substringBefore('-')
          if (typeName in setOf("drawable", "mipmap", "layout", "xml", "raw")) {
            sub.listFiles { f -> f.isFile }?.forEach { assetFile ->
              val resName = assetFile.nameWithoutExtension
              byType.getOrPut(typeName) { linkedMapOf() }[resName] = "res/${sub.name}/${assetFile.name}"
            }
          }
        }
      }
    }

    val idLookup = linkedMapOf<String, Int>()
    val ordered = linkedMapOf<String, List<Pair<String, String>>>()
    var typeIdx = 1
    byType.forEach { (type, map) ->
      val list = map.entries.map { it.key to it.value }
      ordered[type] = list
      list.forEachIndexed { entryIdx, (name, _) ->
        val resId = (0x7f shl 24) or (typeIdx shl 16) or entryIdx
        idLookup["@$type/$name"] = resId
        idLookup["$type/$name"] = resId
      }
      typeIdx++
    }
    return CollectedResources(ordered, idLookup)
  }

  private fun collectAssetLikeResFiles(resDirs: List<File>): Map<String, ByteArray> {
    val result = linkedMapOf<String, ByteArray>()
    resDirs.filter { it.exists() }.forEach { dir ->
      dir.listFiles()?.forEach { sub ->
        if (sub.isDirectory && !sub.name.startsWith("values")) {
          sub.listFiles { f -> f.isFile }?.forEach { f ->
            result["res/${sub.name}/${f.name}"] = f.readBytes()
          }
        }
      }
    }
    return result
  }

  private fun writeRJava(
    outDir: File,
    namespace: String,
    collected: CollectedResources,
  ): File {
    val pkgDir = File(outDir, "gen/${namespace.replace('.', '/')}").apply { mkdirs() }
    val rFile = File(pkgDir, "R.java")
    val sb = StringBuilder()
    sb.appendLine("package $namespace;")
    sb.appendLine("public final class R {")
    collected.entriesByType.forEach { (type, items) ->
      sb.appendLine("    public static final class $type {")
      items.forEach { (name, _) ->
        val safe = name.replace('.', '_').replace('-', '_')
        val id = collected.idLookup["$type/$name"] ?: 0x7f010000
        sb.appendLine("        public static final int $safe = 0x${id.toString(16)};")
      }
      sb.appendLine("    }")
    }
    sb.appendLine("}")
    rFile.writeText(sb.toString())
    return rFile
  }

  /**
   * Produces a valid Android Binary XML (AXML) file with:
   * - RES_XML_TYPE header (0x0003)
   * - RES_STRING_POOL_TYPE (0x0001) in UTF-8
   * - RES_XML_RESOURCE_MAP_TYPE (0x0180)
   * - Start/End Namespace & Start/End Element chunks
   */
  fun compileManifestToAxml(xmlText: String, resIdLookup: Map<String, Int>): ByteArray {
    val doc =
      DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(xmlText.byteInputStream())

    val strings = mutableListOf<String>()
    val stringMap = linkedMapOf<String, Int>()
    val androidAttrIds = linkedMapOf<Int, Int>() // stringIndex -> android.R.attr id

    val knownAndroidAttrs =
      mapOf(
        "versionCode" to 0x0101021b,
        "versionName" to 0x0101021c,
        "minSdkVersion" to 0x0101020c,
        "targetSdkVersion" to 0x01010270,
        "name" to 0x01010003,
        "label" to 0x01010001,
        "icon" to 0x01010002,
        "exported" to 0x01010010,
        "theme" to 0x01010000,
        "allowBackup" to 0x01010280,
        "supportsRtl" to 0x010103af,
      )

    fun intern(s: String): Int =
      stringMap.getOrPut(s) {
        val idx = strings.size
        strings.add(s)
        idx
      }

    val androidPrefixIdx = intern("android")
    val androidNsUriIdx = intern("http://schemas.android.com/apk/res/android")

    // Pre-intern known android attributes first so resourceMap aligns with first N strings
    val attrNames = mutableListOf<String>()
    fun collectStrings(el: Element) {
      val attrs = el.attributes
      for (i in 0 until attrs.length) {
        val a = attrs.item(i)
        val local = a.localName ?: a.nodeName.substringAfter(':')
        if (a.nodeName.startsWith("android:") && knownAndroidAttrs.containsKey(local)) {
          if (local !in attrNames) attrNames.add(local)
        }
      }
      val children = el.childNodes
      for (i in 0 until children.length) {
        val c = children.item(i)
        if (c.nodeType == Node.ELEMENT_NODE) collectStrings(c as Element)
      }
    }
    collectStrings(doc.documentElement)

    // Rebuild string list cleanly: [attrNames...], then android/uri, then rest
    strings.clear()
    stringMap.clear()
    attrNames.forEach { name ->
      val idx = intern(name)
      androidAttrIds[idx] = knownAndroidAttrs.getValue(name)
    }
    val nsPrefixIdx = intern("android")
    val nsUriIdx = intern("http://schemas.android.com/apk/res/android")

    val events = mutableListOf<ByteArray>()

    fun writeNode(el: Element) {
      val elNsIdx = if (el.namespaceURI != null) intern(el.namespaceURI) else -1
      val elNameIdx = intern(el.localName ?: el.tagName)
      val attrsList = mutableListOf<ElementAttr>()
      val attrs = el.attributes
      for (i in 0 until attrs.length) {
        val a = attrs.item(i)
        if (a.nodeName.startsWith("xmlns")) continue
        val isAndroid = a.nodeName.startsWith("android:")
        val local = a.localName ?: a.nodeName.substringAfter(':')
        val attrNs = if (isAndroid) nsUriIdx else -1
        val attrNameIdx = intern(local)
        val rawVal = a.nodeValue
        val valStrIdx = intern(rawVal)
        val (type, data) = encodeAttributeValue(rawVal, valStrIdx, resIdLookup)
        attrsList.add(ElementAttr(attrNs, attrNameIdx, valStrIdx, type, data))
      }

      // RES_XML_START_ELEMENT_TYPE (0x0102)
      val startSize = 36 + attrsList.size * 20
      val sb = ByteBuffer.allocate(startSize).order(ByteOrder.LITTLE_ENDIAN)
      sb.putShort(0x0102)
      sb.putShort(16)
      sb.putInt(startSize)
      sb.putInt(1) // lineNumber
      sb.putInt(-1) // comment
      sb.putInt(elNsIdx)
      sb.putInt(elNameIdx)
      sb.putShort(20) // attributeStart
      sb.putShort(20) // attributeSize
      sb.putShort(attrsList.size.toShort())
      sb.putShort(0) // idIndex
      sb.putShort(0) // classIndex
      sb.putShort(0) // styleIndex
      attrsList.forEach { at ->
        sb.putInt(at.nsIdx)
        sb.putInt(at.nameIdx)
        sb.putInt(at.rawValIdx)
        sb.putShort(8) // TypedValue size
        sb.put(0) // res0
        sb.put(at.type.toByte())
        sb.putInt(at.data)
      }
      events.add(sb.array())

      val children = el.childNodes
      for (i in 0 until children.length) {
        val c = children.item(i)
        if (c.nodeType == Node.ELEMENT_NODE) writeNode(c as Element)
      }

      // RES_XML_END_ELEMENT_TYPE (0x0103)
      val eb = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
      eb.putShort(0x0103)
      eb.putShort(16)
      eb.putInt(24)
      eb.putInt(1)
      eb.putInt(-1)
      eb.putInt(elNsIdx)
      eb.putInt(elNameIdx)
      events.add(eb.array())
    }

    writeNode(doc.documentElement)

    val stringPoolChunk = buildStringPoolChunk(strings)
    val resMapChunk = buildResourceMapChunk(attrNames.indices.map { androidAttrIds.getValue(it) })
    val startNsChunk = buildNamespaceChunk(0x0100, nsPrefixIdx, nsUriIdx)
    val endNsChunk = buildNamespaceChunk(0x0101, nsPrefixIdx, nsUriIdx)

    val bodySize =
      stringPoolChunk.size +
        resMapChunk.size +
        startNsChunk.size +
        events.sumOf { it.size } +
        endNsChunk.size
    val totalSize = 8 + bodySize

    val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
    out.putShort(0x0003) // RES_XML_TYPE
    out.putShort(8)
    out.putInt(totalSize)
    out.put(stringPoolChunk)
    out.put(resMapChunk)
    out.put(startNsChunk)
    events.forEach { out.put(it) }
    out.put(endNsChunk)
    return out.array()
  }

  private data class ElementAttr(
    val nsIdx: Int,
    val nameIdx: Int,
    val rawValIdx: Int,
    val type: Int,
    val data: Int,
  )

  private fun encodeAttributeValue(
    raw: String,
    strIdx: Int,
    resIdLookup: Map<String, Int>,
  ): Pair<Int, Int> {
    if (raw == "true") return 0x12 to -1
    if (raw == "false") return 0x12 to 0
    raw.toIntOrNull()?.let { return 0x10 to it }
    resIdLookup[raw]?.let { return 0x01 to it }
    return 0x03 to strIdx // TYPE_STRING
  }

  private fun buildNamespaceChunk(type: Int, prefixIdx: Int, uriIdx: Int): ByteArray {
    val bb = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
    bb.putShort(type.toShort())
    bb.putShort(16)
    bb.putInt(24)
    bb.putInt(1)
    bb.putInt(-1)
    bb.putInt(prefixIdx)
    bb.putInt(uriIdx)
    return bb.array()
  }

  private fun buildResourceMapChunk(ids: List<Int>): ByteArray {
    val size = 8 + ids.size * 4
    val bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    bb.putShort(0x0180)
    bb.putShort(8)
    bb.putInt(size)
    ids.forEach { bb.putInt(it) }
    return bb.array()
  }

  fun buildStringPoolChunk(strings: List<String>): ByteArray {
    val headerSize = 28
    val offsetsSize = strings.size * 4
    val strData = ByteArrayOutputStream()
    val offsets = IntArray(strings.size)
    strings.forEachIndexed { idx, s ->
      offsets[idx] = strData.size()
      val utf8 = s.toByteArray(Charsets.UTF_8)
      writeLength8(strData, s.length)
      writeLength8(strData, utf8.size)
      strData.write(utf8)
      strData.write(0)
    }
    while (strData.size() % 4 != 0) strData.write(0)
    val stringsStart = headerSize + offsetsSize
    val totalSize = stringsStart + strData.size()

    val bb = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
    bb.putShort(0x0001) // RES_STRING_POOL_TYPE
    bb.putShort(headerSize.toShort())
    bb.putInt(totalSize)
    bb.putInt(strings.size)
    bb.putInt(0) // styleCount
    bb.putInt(1 shl 8) // UTF8_FLAG
    bb.putInt(stringsStart)
    bb.putInt(0) // stylesStart
    offsets.forEach { bb.putInt(it) }
    bb.put(strData.toByteArray())
    return bb.array()
  }

  private fun writeLength8(out: ByteArrayOutputStream, len: Int) {
    if (len < 0x80) {
      out.write(len)
    } else {
      out.write(0x80 or ((len shr 8) and 0x7F))
      out.write(len and 0xFF)
    }
  }

  fun buildResourcesArsc(packageName: String, collected: CollectedResources): ByteArray {
    val valueStrings = mutableListOf<String>()
    val valueStrIdx = linkedMapOf<String, Int>()
    fun internVal(s: String): Int =
      valueStrIdx.getOrPut(s) {
        val i = valueStrings.size
        valueStrings.add(s)
        i
      }

    val typeNames = collected.entriesByType.keys.toList()
    val keyNames = mutableListOf<String>()
    val keyIdxMap = linkedMapOf<String, Int>()
    fun internKey(k: String): Int =
      keyIdxMap.getOrPut(k) {
        val i = keyNames.size
        keyNames.add(k)
        i
      }

    collected.entriesByType.values.flatten().forEach { (name, value) ->
      internKey(name)
      internVal(value)
    }

    val globalPool = buildStringPoolChunk(valueStrings)
    val typePool = buildStringPoolChunk(typeNames.ifEmpty { listOf("string") })
    val keyPool = buildStringPoolChunk(keyNames.ifEmpty { listOf("app_name") })

    val typeChunks = ByteArrayOutputStream()
    var typeId = 1
    val entries =
      if (collected.entriesByType.isEmpty()) mapOf("string" to listOf("app_name" to "App"))
      else collected.entriesByType

    entries.forEach { (_, items) ->
      // RES_TABLE_TYPE_SPEC_TYPE (0x0202)
      val specSize = 16 + items.size * 4
      val specBuf = ByteBuffer.allocate(specSize).order(ByteOrder.LITTLE_ENDIAN)
      specBuf.putShort(0x0202)
      specBuf.putShort(16)
      specBuf.putInt(specSize)
      specBuf.put(typeId.toByte())
      specBuf.put(0)
      specBuf.putShort(0)
      specBuf.putInt(items.size)
      repeat(items.size) { specBuf.putInt(0) }
      typeChunks.write(specBuf.array())

      // RES_TABLE_TYPE_TYPE (0x0201)
      val headerSize = 84
      val offsetsSize = items.size * 4
      val entriesStart = headerSize + offsetsSize
      val entriesBuf = ByteArrayOutputStream()
      val entryOffsets = IntArray(items.size)
      items.forEachIndexed { idx, (name, value) ->
        entryOffsets[idx] = entriesBuf.size()
        val eb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        eb.putShort(8) // ResTable_entry size
        eb.putShort(0) // flags
        eb.putInt(internKey(name))
        eb.putShort(8) // Res_value size
        eb.put(0)
        eb.put(0x03) // TYPE_STRING
        eb.putInt(internVal(value))
        entriesBuf.write(eb.array())
      }
      val typeChunkSize = entriesStart + entriesBuf.size()
      val tb = ByteBuffer.allocate(typeChunkSize).order(ByteOrder.LITTLE_ENDIAN)
      tb.putShort(0x0201)
      tb.putShort(headerSize.toShort())
      tb.putInt(typeChunkSize)
      tb.put(typeId.toByte())
      tb.put(0)
      tb.putShort(0)
      tb.putInt(items.size)
      tb.putInt(entriesStart)
      // ResTable_config (64 bytes, first int = size 64)
      tb.putInt(64)
      tb.position(headerSize)
      entryOffsets.forEach { tb.putInt(it) }
      tb.put(entriesBuf.toByteArray())
      typeChunks.write(tb.array())
      typeId++
    }

    val pkgHeaderSize = 288
    val typePoolOffset = pkgHeaderSize
    val keyPoolOffset = typePoolOffset + typePool.size
    val pkgBodySize = typePool.size + keyPool.size + typeChunks.size()
    val pkgChunkSize = pkgHeaderSize + pkgBodySize

    val pkgBuf = ByteBuffer.allocate(pkgChunkSize).order(ByteOrder.LITTLE_ENDIAN)
    pkgBuf.putShort(0x0200) // RES_TABLE_PACKAGE_TYPE
    pkgBuf.putShort(pkgHeaderSize.toShort())
    pkgBuf.putInt(pkgChunkSize)
    pkgBuf.putInt(0x7f) // package id
    val pkgChars = packageName.take(127)
    for (i in pkgChars.indices) {
      pkgBuf.putChar(pkgChars[i])
    }
    pkgBuf.position(12 + 256)
    pkgBuf.putInt(typePoolOffset)
    pkgBuf.putInt(typeNames.size)
    pkgBuf.putInt(keyPoolOffset)
    pkgBuf.putInt(keyNames.size)
    pkgBuf.putInt(pkgHeaderSize) // typeIdOffset
    pkgBuf.put(typePool)
    pkgBuf.put(keyPool)
    pkgBuf.put(typeChunks.toByteArray())

    val tableTotalSize = 12 + globalPool.size + pkgChunkSize
    val tableBuf = ByteBuffer.allocate(tableTotalSize).order(ByteOrder.LITTLE_ENDIAN)
    tableBuf.putShort(0x0002) // RES_TABLE_TYPE
    tableBuf.putShort(12)
    tableBuf.putInt(tableTotalSize)
    tableBuf.putInt(1) // packageCount
    tableBuf.put(globalPool)
    tableBuf.put(pkgBuf.array())
    return tableBuf.array()
  }
}
