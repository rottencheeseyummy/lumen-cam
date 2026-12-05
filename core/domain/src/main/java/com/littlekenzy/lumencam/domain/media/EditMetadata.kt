package com.littlekenzy.lumencam.domain.media

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Normalised bounding box of a generated or edited region (0..1 in image coordinates). */
data class GeneratedRegionMeta(
    val tool: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val source: String = "on-device",
)

/** Provenance note embedded into XMP / C2PA assertions for edited exports. */
data class EditProvenance(
    val feature: String, // "Magic Eraser" or "Clean Shot"
    val toolsUsed: List<String>,
    val generatedRegions: List<GeneratedRegionMeta>,
    val modelSummary: String,
    val usedCloud: Boolean = false,
)

/**
 * Interface for C2PA Content Credentials signing.
 *
 * Ready for binding to an official C2PA Android JNI library (e.g. `c2pa-rs` / `contentauth/c2pa-android`)
 * without changing callers. Until a signing certificate and C2PA native library are provisioned,
 * [NoOpC2paCredentialsService] records the provenance manifest in XMP via [XmpEditMetadata].
 */
interface C2paCredentialsService {
    val isAvailable: Boolean
    suspend fun signFile(file: File, provenance: EditProvenance): Boolean
}

class NoOpC2paCredentialsService : C2paCredentialsService {
    override val isAvailable: Boolean = false
    override suspend fun signFile(file: File, provenance: EditProvenance): Boolean = false
}

/**
 * Pure-Kotlin JPEG APP1 XMP metadata injector for Magic Eraser & Clean Shot transparency.
 * Preserves existing EXIF APP1 segments intact and writes standard IPTC/LumenCam XMP assertions
 * describing which tools ran and which normalised regions were AI-generated.
 */
object XmpEditMetadata {
    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(StandardCharsets.US_ASCII)
    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(StandardCharsets.US_ASCII)

    fun buildXmpXml(p: EditProvenance): String {
        val tools = escapeXml(p.toolsUsed.distinct().joinToString(", "))
        val regions = p.generatedRegions.joinToString(";") { r ->
            String.format(
                Locale.US,
                "%s:%.3f,%.3f,%.3f,%.3f:%s",
                escapeXml(r.tool), r.left, r.top, r.right, r.bottom, escapeXml(r.source),
            )
        }
        val digitalSourceType = if (p.generatedRegions.isNotEmpty()) {
            "http://cv.iptc.org/newscodes/digitalsourcetype/compositeWithTrainedAlgorithmicMedia"
        } else {
            "http://cv.iptc.org/newscodes/digitalsourcetype/digitalCapture"
        }
        return """
            |<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LumenCam">
            | <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            |  <rdf:Description rdf:about=""
            |    xmlns:xmp="http://ns.adobe.com/xap/1.0/"
            |    xmlns:iptcExt="http://iptc.org/std/Iptc4xmpExt/2008-02-29/"
            |    xmlns:lumencam="https://lumencam.app/ns/edit/1.0/"
            |    xmp:CreatorTool="LumenCam ${escapeXml(p.feature)}"
            |    iptcExt:DigitalSourceType="$digitalSourceType"
            |    lumencam:EditedWith="${escapeXml(p.feature)}"
            |    lumencam:ToolsUsed="$tools"
            |    lumencam:ModelSummary="${escapeXml(p.modelSummary)}"
            |    lumencam:CloudAssisted="${p.usedCloud}"
            |    lumencam:AiGeneratedRegions="$regions"/>
            | </rdf:RDF>
            |</x:xmpmeta>
        """.trimMargin()
    }

    /** Injects or replaces the APP1 XMP segment in a JPEG file in-place (preserving EXIF). */
    fun writeJpegXmp(jpegFile: File, provenance: EditProvenance): Boolean {
        val data = runCatching { jpegFile.readBytes() }.getOrNull() ?: return false
        if (data.size < 4 || (data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) return false
        val xmlBytes = buildXmpXml(provenance).toByteArray(StandardCharsets.UTF_8)
        val payload = XMP_HEADER + xmlBytes
        val segLen = payload.size + 2
        if (segLen > 0xFFFF) return false

        var pos = 2
        var insertAt = 2
        val skipRanges = ArrayList<IntRange>()
        while (pos + 4 <= data.size) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) break
            var mPos = pos + 1
            while (mPos < data.size && (data[mPos].toInt() and 0xFF) == 0xFF) mPos++
            if (mPos >= data.size) break
            val marker = data[mPos].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                pos = mPos + 1
                continue
            }
            if (mPos + 2 >= data.size) break
            val len = ((data[mPos + 1].toInt() and 0xFF) shl 8) or (data[mPos + 2].toInt() and 0xFF)
            val segEnd = (mPos + 1 + len).coerceAtMost(data.size)
            val dataStart = mPos + 3
            if (marker == 0xE0) {
                insertAt = segEnd
            } else if (marker == 0xE1) {
                when {
                    matchesAt(data, dataStart, EXIF_HEADER) -> insertAt = segEnd
                    matchesAt(data, dataStart, XMP_HEADER) -> skipRanges += (pos until segEnd)
                }
            }
            pos = segEnd
        }

        val tmp = File(jpegFile.parentFile, "${jpegFile.name}.xmp.tmp")
        return runCatching {
            BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
                writeWithSkips(out, data, 0, insertAt, skipRanges)
                out.write(0xFF)
                out.write(0xE1)
                out.write((segLen ushr 8) and 0xFF)
                out.write(segLen and 0xFF)
                out.write(payload)
                writeWithSkips(out, data, insertAt, data.size, skipRanges)
            }
            if (!tmp.renameTo(jpegFile)) {
                tmp.copyTo(jpegFile, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrElse {
            tmp.delete()
            false
        }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun matchesAt(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset < 0 || offset + prefix.size > data.size) return false
        for (i in prefix.indices) if (data[offset + i] != prefix[i]) return false
        return true
    }

    private fun writeWithSkips(out: BufferedOutputStream, data: ByteArray, from: Int, to: Int, skips: List<IntRange>) {
        var cursor = from
        for (skip in skips) {
            if (skip.last < cursor || skip.first >= to) continue
            val s = maxOf(skip.first, cursor)
            if (s > cursor) out.write(data, cursor, s - cursor)
            cursor = minOf(skip.last + 1, to)
        }
        if (cursor < to) out.write(data, cursor, to - cursor)
    }
}
