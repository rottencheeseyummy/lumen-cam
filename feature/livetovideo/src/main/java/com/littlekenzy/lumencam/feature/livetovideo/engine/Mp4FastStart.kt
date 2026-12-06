package com.littlekenzy.lumencam.feature.livetovideo.engine

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin MP4 Fast-Start (moov-before-mdat) relocator + metadata comment injector.
 *
 * Moves the `moov` atom immediately after `ftyp`, updates every `stco` / `co64` chunk offset
 * inside `moov` by the exact delta, and embeds a clean `udta/©cmt` note
 * ("Created with LumenCam Live to Video") so messaging/streaming apps play instantly.
 */
object Mp4FastStart {

    const val LUMEN_COMMENT = "Created with LumenCam Live to Video"

    private data class Atom(
        val type: String,
        val offset: Long,
        val size: Long,
        val headerSize: Int,
    )

    /**
     * Rewrites [inputMp4] to [outputMp4] with `moov` placed before `mdat` and all chunk offsets
     * patched. Returns true if fast-start output is valid (either relocated or already fast-start).
     */
    fun optimize(
        inputMp4: File,
        outputMp4: File,
        comment: String = LUMEN_COMMENT,
    ): Boolean {
        if (!inputMp4.isFile || inputMp4.length() < 32L) return false
        val atoms = readTopLevelAtoms(inputMp4)
        val ftyp = atoms.firstOrNull { it.type == "ftyp" } ?: return false
        val moov = atoms.firstOrNull { it.type == "moov" } ?: return false
        val mdat = atoms.firstOrNull { it.type == "mdat" } ?: return false

        // Read entire moov atom (typically a few KB to a few hundred KB)
        val rawMoov = readBytes(inputMp4, moov.offset, moov.size.toInt())
        val commentBox = buildUdtaCommentBox(comment)
        val augmentedMoov = appendChildToContainer(rawMoov, commentBox)

        val alreadyFastStart = moov.offset < mdat.offset
        val offsetShift: Long = if (alreadyFastStart) {
            // Only shifted by the newly appended comment box inside moov!
            commentBox.size.toLong()
        } else {
            // moov moved in front of mdat -> every mdat chunk shifts forward by augmentedMoov.size
            augmentedMoov.size.toLong()
        }

        // Patch all stco / co64 chunk offsets pointing at or after mdat
        patchChunkOffsets(augmentedMoov, 8, augmentedMoov.size, mdat.offset, offsetShift)

        BufferedOutputStream(FileOutputStream(outputMp4), 64 * 1024).use { out ->
            // 1. ftyp first
            copyRange(inputMp4, ftyp.offset, ftyp.size, out)
            // 2. relocated (and comment-tagged) moov immediately after ftyp
            out.write(augmentedMoov)
            // 3. all remaining top-level atoms in original order (mdat, free, etc.)
            for (atom in atoms) {
                if (atom.type == "ftyp" || atom.type == "moov") continue
                copyRange(inputMp4, atom.offset, atom.size, out)
            }
        }
        return isFastStart(outputMp4)
    }

    /** Returns true if `moov` appears before `mdat` in [mp4File]. */
    fun isFastStart(mp4File: File): Boolean {
        if (!mp4File.isFile || mp4File.length() < 24L) return false
        val atoms = readTopLevelAtoms(mp4File)
        val moovIdx = atoms.indexOfFirst { it.type == "moov" }
        val mdatIdx = atoms.indexOfFirst { it.type == "mdat" }
        return moovIdx >= 0 && mdatIdx >= 0 && moovIdx < mdatIdx
    }

    private fun readTopLevelAtoms(file: File): List<Atom> {
        val out = ArrayList<Atom>()
        val len = file.length()
        RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            val hdr = ByteArray(16)
            while (pos + 8 <= len) {
                raf.seek(pos)
                val n = raf.read(hdr, 0, minOf(16L, len - pos).toInt())
                if (n < 8) break
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
                val size32 = bb.int.toLong() and 0xFFFFFFFFL
                val type = String(hdr, 4, 4, StandardCharsets.ISO_8859_1)
                var headerSize = 8
                val atomSize = when (size32) {
                    0L -> len - pos
                    1L -> {
                        if (n < 16) break
                        headerSize = 16
                        bb.position(8)
                        bb.long
                    }
                    else -> size32
                }
                if (atomSize < headerSize || pos + atomSize > len) break
                out += Atom(type, pos, atomSize, headerSize)
                pos += atomSize
            }
        }
        return out
    }

    private fun readBytes(file: File, offset: Long, count: Int): ByteArray {
        val buf = ByteArray(count)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(buf)
        }
        return buf
    }

    private fun copyRange(file: File, offset: Long, length: Long, out: BufferedOutputStream) {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(64 * 1024)
            var rem = length
            while (rem > 0L) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                rem -= n
            }
        }
    }

    private fun appendChildToContainer(container: ByteArray, child: ByteArray): ByteArray {
        val newSize = container.size + child.size
        val out = ByteArray(newSize)
        System.arraycopy(container, 0, out, 0, container.size)
        System.arraycopy(child, 0, out, container.size, child.size)
        ByteBuffer.wrap(out, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(newSize)
        return out
    }

    private fun buildUdtaCommentBox(comment: String): ByteArray {
        val textBytes = comment.toByteArray(StandardCharsets.UTF_8)
        // QuickTime/MP4 udta -> ©cmt (0xA9 'c' 'm' 't') -> 2-byte length + 2-byte lang + UTF-8 text
        val cmtSize = 8 + 4 + textBytes.size
        val udtaSize = 8 + cmtSize
        val bb = ByteBuffer.allocate(udtaSize).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(udtaSize)
        bb.put("udta".toByteArray(StandardCharsets.US_ASCII))
        bb.putInt(cmtSize)
        bb.put(0xA9.toByte())
        bb.put('c'.code.toByte())
        bb.put('m'.code.toByte())
        bb.put('t'.code.toByte())
        bb.putShort(textBytes.size.toShort())
        bb.putShort(0x15C7.toShort()) // 'und' language
        bb.put(textBytes)
        return bb.array()
    }

    private val CONTAINER_BOXES = setOf("moov", "trak", "mdia", "minf", "stbl", "edts")

    private fun patchChunkOffsets(
        data: ByteArray,
        start: Int,
        end: Int,
        mdatOriginalOffset: Long,
        delta: Long,
    ) {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        var pos = start
        while (pos + 8 <= end) {
            val size = bb.getInt(pos).toLong() and 0xFFFFFFFFL
            if (size < 8L || pos + size > end) break
            val type = String(data, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val boxEnd = (pos + size).toInt()
            when (type) {
                in CONTAINER_BOXES -> patchChunkOffsets(data, pos + 8, boxEnd, mdatOriginalOffset, delta)
                "stco" -> {
                    if (pos + 16 <= boxEnd) {
                        val entryCount = bb.getInt(pos + 12)
                        var ePos = pos + 16
                        repeat(entryCount) {
                            if (ePos + 4 <= boxEnd) {
                                val oldOff = bb.getInt(ePos).toLong() and 0xFFFFFFFFL
                                if (oldOff >= mdatOriginalOffset) {
                                    bb.putInt(ePos, (oldOff + delta).toInt())
                                }
                                ePos += 4
                            }
                        }
                    }
                }
                "co64" -> {
                    if (pos + 16 <= boxEnd) {
                        val entryCount = bb.getInt(pos + 12)
                        var ePos = pos + 16
                        repeat(entryCount) {
                            if (ePos + 8 <= boxEnd) {
                                val oldOff = bb.getLong(ePos)
                                if (oldOff >= mdatOriginalOffset) {
                                    bb.putLong(ePos, oldOff + delta)
                                }
                                ePos += 8
                            }
                        }
                    }
                }
            }
            pos = boxEnd
        }
    }
}
