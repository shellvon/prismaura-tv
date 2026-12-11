package tv.prism.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

internal class CencRunTable(
    val starts: LongArray,
    val ends: LongArray,
    val iv16s: ByteArray,
    val ctrOffsets: IntArray,
) {
    val count: Int get() = starts.size

    fun firstIndexEndingAfter(position: Long): Int {
        var lo = 0
        var hi = count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ends[mid] <= position) lo = mid + 1 else hi = mid
        }
        return lo
    }
}

internal sealed interface CencMp4Plan {
    data object Passthrough : CencMp4Plan

    class Decrypted(
        val moovStart: Long,
        val patchedMoov: ByteArray,
        val runs: CencRunTable,
    ) : CencMp4Plan {
        val moovEnd: Long get() = moovStart + patchedMoov.size
    }
}

internal object CencMp4Parser {
    private const val BOX_FTYP = 0x66747970
    private const val BOX_STYP = 0x73747970
    private const val BOX_FREE = 0x66726565
    private const val BOX_SKIP = 0x736B6970
    private const val BOX_WIDE = 0x77696465
    private const val BOX_PDIN = 0x7064696E
    private const val BOX_MOOV = 0x6D6F6F76
    private const val BOX_MVEX = 0x6D766578
    private const val BOX_TRAK = 0x7472616B
    private const val BOX_MDIA = 0x6D646961
    private const val BOX_MINF = 0x6D696E66
    private const val BOX_STBL = 0x7374626C
    private const val BOX_STSD = 0x73747364
    private const val BOX_STSZ = 0x7374737A
    private const val BOX_STZ2 = 0x73747A32
    private const val BOX_STSC = 0x73747363
    private const val BOX_STCO = 0x7374636F
    private const val BOX_CO64 = 0x636F3634
    private const val BOX_SENC = 0x73656E63
    private const val BOX_ENCA = 0x656E6361
    private const val BOX_SINF = 0x73696E66
    private const val BOX_FRMA = 0x66726D61
    private const val BOX_SCHM = 0x7363686D
    private const val BOX_SCHI = 0x73636869
    private const val BOX_TENC = 0x74656E63
    private const val BOX_CENC = 0x63656E63
    private const val MAX_SAMPLE_COUNT = 1_000_000

    internal fun isLikelyTopLevelMp4Box(type: Int): Boolean = when (type) {
        BOX_FTYP, BOX_STYP, BOX_MOOV, BOX_FREE, BOX_SKIP, BOX_WIDE, BOX_PDIN, 0x6D646174 /* mdat */ -> true
        else -> false
    }

    internal fun isPreMoovSkipBox(type: Int): Boolean = when (type) {
        BOX_FTYP, BOX_STYP, BOX_FREE, BOX_SKIP, BOX_WIDE, BOX_PDIN -> true
        else -> false
    }

    internal fun readBoxHeader(buf: ByteArray, off: Int, end: Int): BoxHeader? {
        if (off + 8 > end) return null
        val size32 = u32(buf, off)
        val type = i32(buf, off + 4)
        var headerSize = 8
        var size = size32
        if (size32 == 1L) {
            if (off + 16 > end) return null
            headerSize = 16
            size = i64(buf, off + 8)
        } else if (size32 == 0L) {
            size = (end - off).toLong()
        }
        if (size < headerSize) return null
        return BoxHeader(type, size, headerSize)
    }

    /**
     * Parses a complete `moov` box for non-fragmented CENC audio.
     * Returns [CencMp4Plan.Passthrough] when the file is fragmented (`mvex` present) or unencrypted.
     */
    internal fun parseMoov(moovBytes: ByteArray, moovStartInFile: Long): CencMp4Plan {
        val moovEnd = moovBytes.size
        val moovHdr = readBoxHeader(moovBytes, 0, moovEnd) ?: return CencMp4Plan.Passthrough
        if (moovHdr.type != BOX_MOOV || moovHdr.size != moovEnd.toLong()) return CencMp4Plan.Passthrough

        // Fragmented MP4 carries mvex/moof/pssh and is handled natively by FragmentedMp4Extractor + ClearKey.
        if (findDirectChild(moovBytes, moovHdr.headerSize, moovEnd, BOX_MVEX) != null) {
            return CencMp4Plan.Passthrough
        }

        val patched = moovBytes.copyOf()
        val runs = RunCollector()
        var hasEncryptedTrack = false

        forEachChild(moovBytes, moovHdr.headerSize, moovEnd) { trakOff, trakSize, trakHdr, trakType ->
            if (trakType != BOX_TRAK) return@forEachChild
            val trakEnd = trakOff + trakSize
            val mdia = findDirectChild(moovBytes, trakOff + trakHdr, trakEnd, BOX_MDIA) ?: return@forEachChild
            val minf = findDirectChild(moovBytes, mdia.payloadOff, mdia.end, BOX_MINF) ?: return@forEachChild
            val stbl = findDirectChild(moovBytes, minf.payloadOff, minf.end, BOX_STBL) ?: return@forEachChild
            if (parseEncryptedStbl(moovBytes, patched, stbl.payloadOff, stbl.end, runs)) {
                hasEncryptedTrack = true
            }
        }

        if (!hasEncryptedTrack) return CencMp4Plan.Passthrough
        return CencMp4Plan.Decrypted(moovStartInFile, patched, runs.buildSorted())
    }

    private fun parseEncryptedStbl(
        src: ByteArray,
        patched: ByteArray,
        stblPayload: Int,
        stblEnd: Int,
        runs: RunCollector,
    ): Boolean {
        val stsd = findDirectChild(src, stblPayload, stblEnd, BOX_STSD) ?: return false
        val encEntries = parseStsdEncryptedEntries(src, stsd.payloadOff, stsd.end)
        if (encEntries.isEmpty()) return false

        val stsz = findDirectChild(src, stblPayload, stblEnd, BOX_STSZ)
        val stz2 = if (stsz == null) findDirectChild(src, stblPayload, stblEnd, BOX_STZ2) else null
        val sampleSizes = when {
            stsz != null -> parseStsz(src, stsz.payloadOff, stsz.end)
            stz2 != null -> parseStz2(src, stz2.payloadOff, stz2.end)
            else -> return false
        } ?: return false
        val sampleCount = sampleSizes.size
        if (sampleCount == 0) {
            patchEncryptedEntries(patched, encEntries)
            return true
        }

        val stco = findDirectChild(src, stblPayload, stblEnd, BOX_STCO)
        val co64 = if (stco == null) findDirectChild(src, stblPayload, stblEnd, BOX_CO64) else null
        val chunkOffsets = when {
            stco != null -> parseStco(src, stco.payloadOff, stco.end)
            co64 != null -> parseCo64(src, co64.payloadOff, co64.end)
            else -> return false
        } ?: return false

        val stsc = findDirectChild(src, stblPayload, stblEnd, BOX_STSC) ?: return false
        val (sampleOffsets, sampleSdis) = resolveSampleOffsets(
            src, stsc.payloadOff, stsc.end, chunkOffsets, sampleSizes,
        ) ?: return false

        val senc = findDirectChild(src, stblPayload, stblEnd, BOX_SENC)
        val savedRunCount = runs.size()
        if (senc != null) {
            if (!parseSenc(src, senc.payloadOff, senc.end, encEntries, sampleOffsets, sampleSizes, sampleSdis, runs)) {
                runs.truncate(savedRunCount)
                return false
            }
        } else {
            // Handle constant-IV CENC tracks where senc is omitted.
            for (i in 0 until sampleCount) {
                val entry = encEntries[sampleSdis[i]] ?: continue
                if (entry.defaultIsEncrypted == 0) continue
                if (entry.defaultIvSize != 0 || entry.defaultConstantIv == null) {
                    runs.truncate(savedRunCount)
                    throw UnsupportedAudioEncryptionException("当前 CENC 音频缺少样本加密表")
                }
                val size = sampleSizes[i]
                if (size > 0) {
                    runs.add(sampleOffsets[i], sampleOffsets[i] + size.toLong(), toIv16(entry.defaultConstantIv), 0)
                }
            }
        }
        patchEncryptedEntries(patched, encEntries)
        return true
    }

    private fun patchEncryptedEntries(patched: ByteArray, entries: Map<Int, EncryptedEntry>) {
        // Restore original codec atoms (e.g. 'mp4a' or 'fLaC') and neutralize 'sinf' only after table validation succeeds.
        for (entry in entries.values) {
            System.arraycopy(entry.frmaBytes, 0, patched, entry.entryBoxOff + 4, 4)
            writeBe32(patched, entry.sinfBoxOff + 4, BOX_FREE)
        }
    }

    private fun parseStsdEncryptedEntries(
        src: ByteArray,
        stsdPayload: Int,
        stsdEnd: Int,
    ): Map<Int, EncryptedEntry> {
        if (stsdPayload + 8 > stsdEnd) return emptyMap()
        val entryCount = u32(src, stsdPayload + 4).toInt().coerceAtLeast(0)
        val entries = LinkedHashMap<Int, EncryptedEntry>()
        var cursor = stsdPayload + 8
        for (idx in 1..entryCount) {
            val hdr = readBoxHeader(src, cursor, stsdEnd) ?: break
            val entryEnd = minOf(stsdEnd, cursor + hdr.size.toInt())
            if (hdr.type == BOX_ENCA && cursor + 36 <= entryEnd) {
                val soundVersion = u16(src, cursor + 16)
                val extraHeader = when (soundVersion) {
                    1 -> 16
                    2 -> 36
                    else -> 0
                }
                val childStart = cursor + 36 + extraHeader
                if (childStart <= entryEnd) {
                    val sinf = findDirectChild(src, childStart, entryEnd, BOX_SINF)
                    if (sinf != null) {
                        val parsed = parseSinf(src, sinf.payloadOff, sinf.end, cursor, sinf.boxOff)
                        if (parsed != null) {
                            if (parsed.schemeType != BOX_CENC || parsed.cryptByteBlock != 0 || parsed.skipByteBlock != 0) {
                                throw UnsupportedAudioEncryptionException("暂不支持非 CTR 模式的 CENC 音频加密")
                            }
                            entries[idx] = parsed
                        }
                    }
                }
            }
            cursor = entryEnd
        }
        return entries
    }

    private fun parseSinf(
        src: ByteArray,
        sinfPayload: Int,
        sinfEnd: Int,
        entryBoxOff: Int,
        sinfBoxOff: Int,
    ): EncryptedEntry? {
        val frma = findDirectChild(src, sinfPayload, sinfEnd, BOX_FRMA) ?: return null
        if (frma.payloadOff + 4 > frma.end) return null
        val frmaBytes = src.copyOfRange(frma.payloadOff, frma.payloadOff + 4)

        val schm = findDirectChild(src, sinfPayload, sinfEnd, BOX_SCHM) ?: return null
        if (schm.payloadOff + 8 > schm.end) return null
        val schemeType = i32(src, schm.payloadOff + 4)

        val schi = findDirectChild(src, sinfPayload, sinfEnd, BOX_SCHI) ?: return null
        val tenc = findDirectChild(src, schi.payloadOff, schi.end, BOX_TENC) ?: return null
        if (tenc.payloadOff + 24 > tenc.end) return null

        val version = src[tenc.payloadOff].toInt() and 0xFF
        val patternByte = if (version >= 1) src[tenc.payloadOff + 4].toInt() and 0xFF else 0
        val cryptByteBlock = (patternByte ushr 4) and 0x0F
        val skipByteBlock = patternByte and 0x0F
        val defaultIsEncrypted = src[tenc.payloadOff + 6].toInt() and 0xFF
        val defaultIvSize = src[tenc.payloadOff + 7].toInt() and 0xFF
        if (defaultIvSize !in setOf(0, 8, 16)) {
            throw UnsupportedAudioEncryptionException("不支持的 CENC IV 长度: $defaultIvSize")
        }
        var defaultConstantIv: ByteArray? = null
        if (version >= 1 && defaultIvSize == 0 && tenc.payloadOff + 25 <= tenc.end) {
            val constSize = src[tenc.payloadOff + 24].toInt() and 0xFF
            if (constSize in setOf(8, 16) && tenc.payloadOff + 25 + constSize <= tenc.end) {
                defaultConstantIv = src.copyOfRange(tenc.payloadOff + 25, tenc.payloadOff + 25 + constSize)
            }
        }
        return EncryptedEntry(
            entryBoxOff = entryBoxOff,
            sinfBoxOff = sinfBoxOff,
            frmaBytes = frmaBytes,
            schemeType = schemeType,
            cryptByteBlock = cryptByteBlock,
            skipByteBlock = skipByteBlock,
            defaultIsEncrypted = defaultIsEncrypted,
            defaultIvSize = defaultIvSize,
            defaultConstantIv = defaultConstantIv,
        )
    }

    private fun parseSenc(
        src: ByteArray,
        payloadOff: Int,
        end: Int,
        encEntries: Map<Int, EncryptedEntry>,
        sampleOffsets: LongArray,
        sampleSizes: IntArray,
        sampleSdis: IntArray,
        runs: RunCollector,
    ): Boolean {
        if (payloadOff + 8 > end) return false
        val flags = u32(src, payloadOff).toInt() and 0x00FFFFFF
        val hasSubsamples = (flags and 0x02) != 0
        val rawSencCount = u32(src, payloadOff + 4)
        if (rawSencCount > sampleSizes.size.toLong()) return false
        val sencCount = rawSencCount.toInt()
        var cursor = payloadOff + 8
        for (i in 0 until sencCount) {
            val entry = encEntries[sampleSdis[i]] ?: continue
            val ivBytes = if (entry.defaultIvSize > 0) {
                if (cursor + entry.defaultIvSize > end) return false
                src.copyOfRange(cursor, cursor + entry.defaultIvSize).also { cursor += entry.defaultIvSize }
            } else {
                entry.defaultConstantIv ?: ByteArray(16)
            }
            val iv16 = toIv16(ivBytes)
            val sampleStart = sampleOffsets[i]
            val sampleSize = sampleSizes[i]

            if (hasSubsamples) {
                if (cursor + 2 > end) return false
                val subCount = u16(src, cursor)
                cursor += 2
                var pos = sampleStart
                var ctrOffset = 0
                for (s in 0 until subCount) {
                    if (cursor + 6 > end) return false
                    val clearBytes = u16(src, cursor)
                    val encBytesLong = u32(src, cursor + 2)
                    if (encBytesLong > Int.MAX_VALUE) return false
                    val encBytes = encBytesLong.toInt()
                    cursor += 6
                    pos += clearBytes
                    if (entry.defaultIsEncrypted != 0 && encBytes > 0) {
                        runs.add(pos, pos + encBytes.toLong(), iv16, ctrOffset)
                        ctrOffset += encBytes
                    }
                    pos += encBytes
                }
            } else if (entry.defaultIsEncrypted != 0 && sampleSize > 0) {
                runs.add(sampleStart, sampleStart + sampleSize.toLong(), iv16, 0)
            }
        }
        for (i in sencCount until sampleSizes.size) {
            val entry = encEntries[sampleSdis[i]]
            if (entry != null && entry.defaultIsEncrypted != 0) return false
        }
        return true
    }

    private fun parseStsz(src: ByteArray, payloadOff: Int, end: Int): IntArray? {
        if (payloadOff + 12 > end) return null
        val uniformSize = u32(src, payloadOff + 4)
        val count = u32(src, payloadOff + 8)
        if (uniformSize > Int.MAX_VALUE || count > MAX_SAMPLE_COUNT.toLong()) return null
        val sampleCount = count.toInt()
        if (uniformSize != 0L) {
            val fixed = uniformSize.toInt()
            return IntArray(sampleCount) { fixed }
        }
        if (payloadOff + 12L + count * 4L > end.toLong()) return null
        val out = IntArray(sampleCount)
        for (i in 0 until sampleCount) {
            val size = u32(src, payloadOff + 12 + i * 4)
            if (size > Int.MAX_VALUE) return null
            out[i] = size.toInt()
        }
        return out
    }

    private fun parseStz2(src: ByteArray, payloadOff: Int, end: Int): IntArray? {
        if (payloadOff + 12 > end) return null
        val fieldSize = u32(src, payloadOff + 4).toInt() and 0xFF
        val count = u32(src, payloadOff + 8)
        if (count > MAX_SAMPLE_COUNT.toLong()) return null
        val requiredBytes = when (fieldSize) {
            4 -> (count + 1L) ushr 1
            8 -> count
            16 -> count * 2L
            32 -> count * 4L
            else -> return null
        }
        val off = payloadOff + 12
        if (off.toLong() + requiredBytes > end.toLong()) return null
        val sampleCount = count.toInt()
        val out = IntArray(sampleCount)
        for (i in 0 until sampleCount) {
            out[i] = when (fieldSize) {
                4 -> {
                    val b = src[off + (i ushr 1)].toInt() and 0xFF
                    if ((i and 1) == 0) (b ushr 4) else (b and 0x0F)
                }
                8 -> src[off + i].toInt() and 0xFF
                16 -> u16(src, off + i * 2)
                else -> {
                    val size = u32(src, off + i * 4)
                    if (size > Int.MAX_VALUE) return null
                    size.toInt()
                }
            }
        }
        return out
    }

    private fun parseStco(src: ByteArray, payloadOff: Int, end: Int): LongArray? {
        if (payloadOff + 8 > end) return null
        val count = u32(src, payloadOff + 4)
        if (count > MAX_SAMPLE_COUNT.toLong() || payloadOff + 8L + count * 4L > end.toLong()) return null
        return LongArray(count.toInt()) { i -> u32(src, payloadOff + 8 + i * 4) }
    }

    private fun parseCo64(src: ByteArray, payloadOff: Int, end: Int): LongArray? {
        if (payloadOff + 8 > end) return null
        val count = u32(src, payloadOff + 4)
        if (count > MAX_SAMPLE_COUNT.toLong() || payloadOff + 8L + count * 8L > end.toLong()) return null
        return LongArray(count.toInt()) { i -> i64(src, payloadOff + 8 + i * 8) }
    }

    private fun parseStsc(src: ByteArray, payloadOff: Int, end: Int): List<StscEntry>? {
        if (payloadOff + 8 > end) return null
        val count = u32(src, payloadOff + 4)
        if (count > MAX_SAMPLE_COUNT.toLong() || payloadOff + 8L + count * 12L > end.toLong()) return null
        val entryCount = count.toInt()
        val out = ArrayList<StscEntry>(entryCount)
        for (i in 0 until entryCount) {
            val base = payloadOff + 8 + i * 12
            val firstChunk = u32(src, base)
            val samplesPerChunk = u32(src, base + 4)
            val sdi = u32(src, base + 8)
            if (firstChunk == 0L || firstChunk > Int.MAX_VALUE || samplesPerChunk > Int.MAX_VALUE || sdi > Int.MAX_VALUE) {
                return null
            }
            out.add(StscEntry(firstChunk.toInt(), samplesPerChunk.toInt(), sdi.toInt()))
        }
        return out
    }

    private fun resolveSampleOffsets(
        src: ByteArray,
        stscPayload: Int,
        stscEnd: Int,
        chunkOffsets: LongArray,
        sampleSizes: IntArray,
    ): Pair<LongArray, IntArray>? {
        val entries = parseStsc(src, stscPayload, stscEnd) ?: return null
        if (entries.isEmpty()) return null
        val sampleCount = sampleSizes.size
        val offsets = LongArray(sampleCount)
        val sdis = IntArray(sampleCount)
        var sampleIdx = 0
        var stscIdx = 0
        for (chunkIdx in chunkOffsets.indices) {
            val chunkOneBased = chunkIdx + 1
            while (stscIdx + 1 < entries.size && chunkOneBased >= entries[stscIdx + 1].firstChunk) {
                stscIdx++
            }
            val entry = entries[stscIdx]
            var pos = chunkOffsets[chunkIdx]
            repeat(entry.samplesPerChunk) {
                if (sampleIdx >= sampleCount) return offsets to sdis
                offsets[sampleIdx] = pos
                sdis[sampleIdx] = entry.sdi
                pos += sampleSizes[sampleIdx].toLong()
                sampleIdx++
            }
        }
        return if (sampleIdx == sampleCount) offsets to sdis else null
    }

    private fun toIv16(iv: ByteArray): ByteArray {
        val out = ByteArray(16)
        iv.copyInto(out, 0, 0, minOf(iv.size, 16))
        return out
    }

    private inline fun forEachChild(
        buf: ByteArray,
        start: Int,
        end: Int,
        action: (off: Int, size: Int, headerSize: Int, type: Int) -> Unit,
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val hdr = readBoxHeader(buf, pos, end) ?: break
            val size = minOf(end - pos, hdr.size.toInt())
            if (size < hdr.headerSize) break
            action(pos, size, hdr.headerSize, hdr.type)
            pos += size
        }
    }

    private fun findDirectChild(buf: ByteArray, start: Int, end: Int, targetType: Int): BoxSlice? {
        var pos = start
        while (pos + 8 <= end) {
            val hdr = readBoxHeader(buf, pos, end) ?: break
            val size = minOf(end - pos, hdr.size.toInt())
            if (size < hdr.headerSize) break
            if (hdr.type == targetType) return BoxSlice(pos, pos + hdr.headerSize, pos + size)
            pos += size
        }
        return null
    }

    private fun writeBe32(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value ushr 24).toByte()
        buf[off + 1] = (value ushr 16).toByte()
        buf[off + 2] = (value ushr 8).toByte()
        buf[off + 3] = value.toByte()
    }

    internal fun i32(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

    internal fun u32(buf: ByteArray, off: Int): Long = i32(buf, off).toLong() and 0xFFFFFFFFL

    private fun u16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun i64(buf: ByteArray, off: Int): Long =
        ((u32(buf, off)) shl 32) or u32(buf, off + 4)

    internal data class BoxHeader(val type: Int, val size: Long, val headerSize: Int)
    private data class BoxSlice(val boxOff: Int, val payloadOff: Int, val end: Int)
    private data class StscEntry(val firstChunk: Int, val samplesPerChunk: Int, val sdi: Int)
    private class EncryptedEntry(
        val entryBoxOff: Int,
        val sinfBoxOff: Int,
        val frmaBytes: ByteArray,
        val schemeType: Int,
        val cryptByteBlock: Int,
        val skipByteBlock: Int,
        val defaultIsEncrypted: Int,
        val defaultIvSize: Int,
        val defaultConstantIv: ByteArray?,
    )

    private class RunCollector {
        private var count = 0
        private var starts = LongArray(64)
        private var ends = LongArray(64)
        private var ivs = ByteArray(64 * 16)
        private var ctrOffsets = IntArray(64)

        fun size(): Int = count

        fun truncate(newCount: Int) {
            if (newCount < count) count = newCount
        }

        fun add(start: Long, end: Long, iv16: ByteArray, ctrOffset: Int) {
            if (end <= start) return
            if (count == starts.size) {
                val cap = count * 2
                starts = starts.copyOf(cap)
                ends = ends.copyOf(cap)
                ivs = ivs.copyOf(cap * 16)
                ctrOffsets = ctrOffsets.copyOf(cap)
            }
            starts[count] = start
            ends[count] = end
            iv16.copyInto(ivs, count * 16, 0, 16)
            ctrOffsets[count] = ctrOffset
            count++
        }

        fun buildSorted(): CencRunTable {
            var sorted = true
            for (i in 1 until count) {
                if (starts[i] < starts[i - 1]) { sorted = false; break }
            }
            if (sorted) {
                return CencRunTable(
                    starts.copyOf(count),
                    ends.copyOf(count),
                    ivs.copyOf(count * 16),
                    ctrOffsets.copyOf(count),
                )
            }
            val order = Array(count) { it }
            order.sortBy { starts[it] }
            val s = LongArray(count)
            val e = LongArray(count)
            val iv = ByteArray(count * 16)
            val c = IntArray(count)
            for (i in 0 until count) {
                val srcIdx = order[i]
                s[i] = starts[srcIdx]
                e[i] = ends[srcIdx]
                ivs.copyInto(iv, i * 16, srcIdx * 16, srcIdx * 16 + 16)
                c[i] = ctrOffsets[srcIdx]
            }
            return CencRunTable(s, e, iv, c)
        }
    }
}

/**
 * Software AES-128-CTR decryptor for non-fragmented CENC MP4 streams (`cek` + `stbl/tenc/senc`).
 * Leaves fragmented MP4 (`mvex`) and non-MP4 streams untouched so Media3 DRM/extractors handle them.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class CencMp4DataSource(
    private val upstream: DataSource,
    private val key: ByteArray,
    private val planRef: AtomicReference<CencMp4Plan?> = AtomicReference(null),
) : DataSource {
    companion object {
        private const val MAX_PRE_MOOV_BYTES = 2 * 1024 * 1024
        private const val MAX_MOOV_BYTES = 16 * 1024 * 1024
    }

    private val ecbCipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    }
    private val counterBlock = ByteArray(16)
    private val keystream = ByteArray(16)

    private var position = 0L
    private var openEndPosition = C.LENGTH_UNSET.toLong()
    private var prefixStart = 0L
    private var prefixBytes: ByteArray? = null

    override fun open(dataSpec: DataSpec): Long {
        position = dataSpec.position
        prefixStart = 0L
        prefixBytes = null
        val upstreamLen = upstream.open(dataSpec)
        openEndPosition = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.position + dataSpec.length
        } else if (upstreamLen != C.LENGTH_UNSET.toLong()) {
            dataSpec.position + upstreamLen
        } else {
            C.LENGTH_UNSET.toLong()
        }

        if (planRef.get() == null) {
            probeHeaderBoxesIfApplicable(dataSpec)
        }
        return upstreamLen
    }

    private fun probeHeaderBoxesIfApplicable(dataSpec: DataSpec) {
        if (dataSpec.position == 0L) {
            var buf = ByteArray(1024)
            var len = 0
            // Wait up to 8 bytes to identify whether this stream is an MP4 container.
            if (!readIntoBuffer(buf, 0, 8).also { len = it }.let { it == 8 }) {
                if (len == 0 || !isBoundedShortRead(dataSpec)) planRef.compareAndSet(null, CencMp4Plan.Passthrough)
                prefixStart = 0L
                prefixBytes = buf.copyOf(len)
                return
            }
            val firstHdr = CencMp4Parser.readBoxHeader(buf, 0, len)
            if (firstHdr == null || !CencMp4Parser.isLikelyTopLevelMp4Box(firstHdr.type)) {
                planRef.compareAndSet(null, CencMp4Plan.Passthrough)
                prefixStart = 0L
                prefixBytes = buf.copyOf(len)
                return
            }
            var boxOff = 0
            while (true) {
                if (boxOff + 16 > len) {
                    val need = boxOff + 16
                    if (need > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, need))
                    val got = readIntoBuffer(buf, len, need - len)
                    len += got
                    if (boxOff + 8 > len) {
                        prefixStart = 0L
                        prefixBytes = buf.copyOf(len)
                        return
                    }
                }
                val hdr = CencMp4Parser.readBoxHeader(buf, boxOff, len)
                if (hdr == null) {
                    planRef.compareAndSet(null, CencMp4Plan.Passthrough)
                    prefixStart = 0L
                    prefixBytes = buf.copyOf(len)
                    return
                }
                if (hdr.type == 0x6D6F6F76 /* moov */) {
                    if (hdr.size > MAX_MOOV_BYTES ||
                        (openEndPosition != C.LENGTH_UNSET.toLong() && boxOff + hdr.size > openEndPosition)
                    ) {
                        // Bounded small probe (e.g., sniffer window) or oversized moov: serve buffered header without caching passthrough forever on bounded probe.
                        if (hdr.size > MAX_MOOV_BYTES) planRef.compareAndSet(null, CencMp4Plan.Passthrough)
                        prefixStart = 0L
                        prefixBytes = buf.copyOf(len)
                        return
                    }
                    val moovSize = hdr.size.toInt()
                    val totalEnd = boxOff + moovSize
                    if (totalEnd > buf.size) buf = buf.copyOf(totalEnd)
                    val remaining = totalEnd - len
                    if (remaining > 0) {
                        val got = readIntoBuffer(buf, len, remaining)
                        len += got
                        if (len < totalEnd) {
                            prefixStart = 0L
                            prefixBytes = buf.copyOf(len)
                            return
                        }
                    }
                    val moovBytes = buf.copyOfRange(boxOff, totalEnd)
                    val parsed = CencMp4Parser.parseMoov(moovBytes, boxOff.toLong())
                    planRef.compareAndSet(null, parsed)
                    if (parsed is CencMp4Plan.Decrypted) {
                        parsed.patchedMoov.copyInto(buf, boxOff, 0, moovSize)
                    }
                    prefixStart = 0L
                    prefixBytes = buf.copyOf(totalEnd)
                    return
                }
                if (!CencMp4Parser.isPreMoovSkipBox(hdr.type) || hdr.size > MAX_PRE_MOOV_BYTES || boxOff + hdr.size > MAX_PRE_MOOV_BYTES) {
                    // Encountered mdat before moov (non-faststart MP4): do not cache Passthrough yet;
                    // Mp4Extractor will seek straight to moov next.
                    prefixStart = 0L
                    prefixBytes = buf.copyOf(len)
                    return
                }
                val nextOff = (boxOff + hdr.size).toInt()
                if (nextOff > len) {
                    if (nextOff > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, nextOff + 16))
                    val got = readIntoBuffer(buf, len, nextOff - len)
                    len += got
                    if (len < nextOff) {
                        prefixStart = 0L
                        prefixBytes = buf.copyOf(len)
                        return
                    }
                }
                boxOff = nextOff
            }
        } else {
            // Non-zero open before plan is known (e.g., Mp4Extractor seeking straight to moov at EOF).
            val head = ByteArray(16)
            val got = readIntoBuffer(head, 0, 8)
            if (got < 8) {
                prefixStart = dataSpec.position
                prefixBytes = head.copyOf(got)
                return
            }
            val hdr = CencMp4Parser.readBoxHeader(head, 0, got)
            if (hdr == null || hdr.type != 0x6D6F6F76 /* moov */ || hdr.size > MAX_MOOV_BYTES ||
                (openEndPosition != C.LENGTH_UNSET.toLong() && dataSpec.position + hdr.size > openEndPosition)
            ) {
                prefixStart = dataSpec.position
                prefixBytes = head.copyOf(got)
                return
            }
            val moovSize = hdr.size.toInt()
            val moovBuf = ByteArray(moovSize)
            head.copyInto(moovBuf, 0, 0, got)
            val extra = readIntoBuffer(moovBuf, got, moovSize - got)
            val total = got + extra
            if (total < moovSize) {
                prefixStart = dataSpec.position
                prefixBytes = moovBuf.copyOf(total)
                return
            }
            val parsed = CencMp4Parser.parseMoov(moovBuf, dataSpec.position)
            planRef.compareAndSet(null, parsed)
            prefixStart = dataSpec.position
            prefixBytes = if (parsed is CencMp4Plan.Decrypted) parsed.patchedMoov else moovBuf
        }
    }

    private fun isBoundedShortRead(dataSpec: DataSpec): Boolean =
        dataSpec.length != C.LENGTH_UNSET.toLong() && dataSpec.length < 64L

    private fun readIntoBuffer(dst: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = upstream.read(dst, offset + total, length - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val prefix = prefixBytes
        val readCount: Int
        val readStart = position
        if (prefix != null && position >= prefixStart && position < prefixStart + prefix.size) {
            val prefixOffset = (position - prefixStart).toInt()
            readCount = minOf(length, prefix.size - prefixOffset)
            prefix.copyInto(buffer, offset, prefixOffset, prefixOffset + readCount)
            position += readCount
            // prefixBytes already has patched moov when applicable, and does not overlap mdat samples.
            return readCount
        }
        readCount = upstream.read(buffer, offset, length)
        if (readCount <= 0) return readCount
        position += readCount

        val plan = planRef.get() as? CencMp4Plan.Decrypted ?: return readCount
        val readEnd = readStart + readCount
        // Overlay patched moov if a later seek re-reads moov bytes.
        if (readStart < plan.moovEnd && readEnd > plan.moovStart) {
            val ovStart = maxOf(readStart, plan.moovStart)
            val ovEnd = minOf(readEnd, plan.moovEnd)
            val srcOff = (ovStart - plan.moovStart).toInt()
            val dstOff = offset + (ovStart - readStart).toInt()
            plan.patchedMoov.copyInto(buffer, dstOff, srcOff, srcOff + (ovEnd - ovStart).toInt())
        }
        decryptRunsInRange(plan.runs, readStart, readEnd, buffer, offset)
        return readCount
    }

    private fun decryptRunsInRange(
        runs: CencRunTable,
        readStart: Long,
        readEnd: Long,
        buffer: ByteArray,
        baseOffset: Int,
    ) {
        if (runs.count == 0) return
        var idx = runs.firstIndexEndingAfter(readStart)
        while (idx < runs.count && runs.starts[idx] < readEnd) {
            val ovStart = maxOf(readStart, runs.starts[idx])
            val ovEnd = minOf(readEnd, runs.ends[idx])
            if (ovEnd > ovStart) {
                val streamStartByte = runs.ctrOffsets[idx].toLong() + (ovStart - runs.starts[idx])
                decryptCtrSpan(
                    ivOffset = idx * 16,
                    ivPool = runs.iv16s,
                    streamStartByte = streamStartByte,
                    buffer = buffer,
                    bufOffset = baseOffset + (ovStart - readStart).toInt(),
                    length = (ovEnd - ovStart).toInt(),
                )
            }
            idx++
        }
    }

    private fun decryptCtrSpan(
        ivOffset: Int,
        ivPool: ByteArray,
        streamStartByte: Long,
        buffer: ByteArray,
        bufOffset: Int,
        length: Int,
    ) {
        var blockIndex = streamStartByte ushr 4
        var inBlock = (streamStartByte and 15L).toInt()
        var pos = 0
        var needEncrypt = true
        while (pos < length) {
            if (needEncrypt) {
                addBlockCounter(ivPool, ivOffset, blockIndex, counterBlock)
                ecbCipher.doFinal(counterBlock, 0, 16, keystream, 0)
                needEncrypt = false
            }
            val chunk = minOf(16 - inBlock, length - pos)
            for (k in 0 until chunk) {
                val idx = bufOffset + pos + k
                buffer[idx] = (buffer[idx].toInt() xor keystream[inBlock + k].toInt()).toByte()
            }
            pos += chunk
            inBlock += chunk
            if (inBlock == 16) {
                inBlock = 0
                blockIndex++
                needEncrypt = true
            }
        }
    }

    private fun addBlockCounter(ivPool: ByteArray, ivOffset: Int, blockIndex: Long, out: ByteArray) {
        ivPool.copyInto(out, 0, ivOffset, ivOffset + 16)
        var carry = blockIndex
        var i = 15
        while (i >= 0 && carry != 0L) {
            val sum = (out[i].toInt() and 0xFF).toLong() + (carry and 0xFFL)
            out[i] = sum.toByte()
            carry = (carry ushr 8) + (sum ushr 8)
            i--
        }
    }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() {
        try { upstream.close() }
        finally {
            position = 0L
            openEndPosition = C.LENGTH_UNSET.toLong()
            prefixStart = 0L
            prefixBytes = null
        }
    }
}
