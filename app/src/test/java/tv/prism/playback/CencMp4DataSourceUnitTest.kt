package tv.prism.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class CencMp4DataSourceUnitTest {
    private val key = ByteArray(16) { (0x10 + it).toByte() }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        writeBe32(out, 0, out.size)
        type.toByteArray(Charsets.US_ASCII).copyInto(out, 4)
        payload.copyInto(out, 8)
        return out
    }

    private fun fullBox(type: String, version: Int, flags: Int, body: ByteArray): ByteArray {
        val payload = ByteArray(4 + body.size)
        payload[0] = version.toByte()
        payload[1] = ((flags ushr 16) and 0xFF).toByte()
        payload[2] = ((flags ushr 8) and 0xFF).toByte()
        payload[3] = (flags and 0xFF).toByte()
        body.copyInto(payload, 4)
        return box(type, payload)
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEach(out::write)
        return out.toByteArray()
    }

    private fun writeBe32(dst: ByteArray, off: Int, value: Int) {
        dst[off] = (value ushr 24).toByte()
        dst[off + 1] = (value ushr 16).toByte()
        dst[off + 2] = (value ushr 8).toByte()
        dst[off + 3] = value.toByte()
    }

    private fun writeBe16(dst: ByteArray, off: Int, value: Int) {
        dst[off] = (value ushr 8).toByte()
        dst[off + 1] = value.toByte()
    }

    private fun aesCtr(keyBytes: ByteArray, ivBytes: ByteArray, plain: ByteArray): ByteArray {
        val iv16 = ByteArray(16)
        ivBytes.copyInto(iv16, 0, 0, minOf(ivBytes.size, 16))
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv16))
        return cipher.doFinal(plain)
    }

    private fun buildEncryptedAudioEntry(frmaCodec: String, extraBox: ByteArray, ivSize: Int, constIv: ByteArray? = null): ByteArray {
        val frma = box("frma", frmaCodec.toByteArray(Charsets.US_ASCII))
        val schm = fullBox("schm", 0, 0, "cenc".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 1, 0, 0))
        val tencBody = ByteArray(20 + if (ivSize == 0 && constIv != null) 1 + constIv.size else 0)
        if (ivSize == 0 && constIv != null) {
            tencBody[2] = 1
            tencBody[3] = 0
            tencBody[20] = constIv.size.toByte()
            constIv.copyInto(tencBody, 21)
        } else {
            tencBody[2] = 1
            tencBody[3] = ivSize.toByte()
        }
        val tenc = fullBox("tenc", if (ivSize == 0) 1 else 0, 0, tencBody)
        val schi = box("schi", tenc)
        val sinf = box("sinf", concat(frma, schm, schi))
        // 28-byte AudioSampleEntry header + extra codec box + sinf
        val encaPayload = concat(ByteArray(28), extraBox, sinf)
        return box("enca", encaPayload)
    }

    private fun decryptSampleSpan(plan: CencMp4Plan.Decrypted, fileBytes: ByteArray, readStart: Int, readLen: Int): ByteArray {
        val out = fileBytes.copyOfRange(readStart, readStart + readLen)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        val runs = plan.runs
        var idx = runs.firstIndexEndingAfter(readStart.toLong())
        val readEnd = readStart.toLong() + readLen
        val counterBlock = ByteArray(16)
        val keystream = ByteArray(16)
        while (idx < runs.count && runs.starts[idx] < readEnd) {
            val ovStart = maxOf(readStart.toLong(), runs.starts[idx])
            val ovEnd = minOf(readEnd, runs.ends[idx])
            var streamByte = runs.ctrOffsets[idx].toLong() + (ovStart - runs.starts[idx])
            for (pos in ovStart until ovEnd) {
                val blockIdx = streamByte ushr 4
                val inBlock = (streamByte and 15L).toInt()
                runs.iv16s.copyInto(counterBlock, 0, idx * 16, idx * 16 + 16)
                var carry = blockIdx
                var b = 15
                while (b >= 0 && carry != 0L) {
                    val sum = (counterBlock[b].toInt() and 0xFF).toLong() + (carry and 0xFFL)
                    counterBlock[b] = sum.toByte()
                    carry = (carry ushr 8) + (sum ushr 8)
                    b--
                }
                cipher.doFinal(counterBlock, 0, 16, keystream, 0)
                val outIdx = (pos - readStart).toInt()
                out[outIdx] = (out[outIdx].toInt() xor keystream[inBlock].toInt()).toByte()
                streamByte++
            }
            idx++
        }
        return out
    }

    @Test
    fun parseMoovPatchesEncaAndSinfAndDecryptsAacAndFlacSamplesAcrossUnalignedReads() {
        for (codec in listOf("mp4a", "fLaC")) {
            val sample0Plain = ByteArray(45) { (it * 3 + 1).toByte() }
            val sample1Plain = ByteArray(33) { (it * 7 + 5).toByte() }
            val iv0 = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            val iv1 = byteArrayOf(9, 10, 11, 12, 13, 14, 15, 16)
            val sample0Cipher = aesCtr(key, iv0, sample0Plain)
            val sample1Cipher = aesCtr(key, iv1, sample1Plain)

            val stsd = fullBox("stsd", 0, 0, concat(byteArrayOf(0, 0, 0, 1), buildEncryptedAudioEntry(codec, box("esds", ByteArray(8)), ivSize = 8)))
            val stszBody = ByteArray(16).apply {
                writeBe32(this, 0, 0)
                writeBe32(this, 4, 2)
                writeBe32(this, 8, sample0Cipher.size)
                writeBe32(this, 12, sample1Cipher.size)
            }
            val stsz = fullBox("stsz", 0, 0, stszBody)
            val stscBody = ByteArray(16).apply {
                writeBe32(this, 0, 1)
                writeBe32(this, 4, 1)
                writeBe32(this, 8, 2)
                writeBe32(this, 12, 1)
            }
            val stsc = fullBox("stsc", 0, 0, stscBody)
            val sencBody = concat(byteArrayOf(0, 0, 0, 2), iv0, iv1)
            val senc = fullBox("senc", 0, 0, sencBody)

            // Placeholder stco before knowing moov size; rebuild once size is known.
            fun makeMoov(mdatPayloadOffset: Int): ByteArray {
                val stcoBody = ByteArray(8).apply {
                    writeBe32(this, 0, 1)
                    writeBe32(this, 4, mdatPayloadOffset)
                }
                val stco = fullBox("stco", 0, 0, stcoBody)
                val stbl = box("stbl", concat(stsd, stsz, stsc, stco, senc))
                val minf = box("minf", stbl)
                val mdia = box("mdia", minf)
                val trak = box("trak", mdia)
                return box("moov", trak)
            }

            val ftyp = box("ftyp", "M4A ".toByteArray(Charsets.US_ASCII))
            val probeMoov = makeMoov(0)
            val mdatHeaderOffset = ftyp.size + probeMoov.size
            val mdatPayloadOffset = mdatHeaderOffset + 8
            val moov = makeMoov(mdatPayloadOffset)
            val mdat = box("mdat", concat(sample0Cipher, sample1Cipher))
            val fullFile = concat(ftyp, moov, mdat)

            val plan = CencMp4Parser.parseMoov(moov, ftyp.size.toLong())
            assertTrue("Expected Decrypted plan for $codec", plan is CencMp4Plan.Decrypted)
            val decryptedPlan = plan as CencMp4Plan.Decrypted

            val patchedStr = decryptedPlan.patchedMoov.decodeToString()
            assertTrue("Patched moov must expose $codec", patchedStr.contains(codec))
            assertTrue("Patched moov must not retain 'enca'", !patchedStr.contains("enca"))
            assertTrue("Patched moov must neutralize 'sinf'", !patchedStr.contains("sinf"))

            // Read across an unaligned window spanning end of sample0 into mid-sample1.
            val sliceStart = mdatPayloadOffset + 19
            val sliceLen = (sample0Plain.size - 19) + 21
            val got = decryptSampleSpan(decryptedPlan, fullFile, sliceStart, sliceLen)
            val expected = concat(
                sample0Plain.copyOfRange(19, sample0Plain.size),
                sample1Plain.copyOfRange(0, 21),
            )
            assertArrayEquals("Decrypted unaligned span mismatch for $codec", expected, got)
        }
    }

    @Test
    fun parseMoovHandlesSubsampleFlagsAndFragmentedPassthrough() {
        // 1. Subsample CENC (flags = 0x02): 5 clear + 24 encrypted + 3 clear + 12 encrypted
        val clear0 = ByteArray(5) { (0x50 + it).toByte() }
        val encPlain0 = ByteArray(24) { (0x20 + it).toByte() }
        val clear1 = ByteArray(3) { (0x60 + it).toByte() }
        val encPlain1 = ByteArray(12) { (0x30 + it).toByte() }
        val iv = byteArrayOf(7, 6, 5, 4, 3, 2, 1, 0)
        // Per ISO 23001-7, encrypted subsamples form a single contiguous AES-CTR stream.
        val encCipherAll = aesCtr(key, iv, concat(encPlain0, encPlain1))
        val samplePlain = concat(clear0, encPlain0, clear1, encPlain1)
        val sampleCipher = concat(
            clear0,
            encCipherAll.copyOfRange(0, encPlain0.size),
            clear1,
            encCipherAll.copyOfRange(encPlain0.size, encPlain0.size + encPlain1.size),
        )

        val stsd = fullBox("stsd", 0, 0, concat(byteArrayOf(0, 0, 0, 1), buildEncryptedAudioEntry("mp4a", ByteArray(0), ivSize = 8)))
        val stsz = fullBox("stsz", 0, 0, ByteArray(12).apply {
            writeBe32(this, 0, sampleCipher.size)
            writeBe32(this, 4, 1)
        })
        val stsc = fullBox("stsc", 0, 0, ByteArray(16).apply {
            writeBe32(this, 0, 1); writeBe32(this, 4, 1); writeBe32(this, 8, 1); writeBe32(this, 12, 1)
        })
        val subBuf = ByteArray(2 + 12).apply {
            writeBe16(this, 0, 2)
            writeBe16(this, 2, clear0.size); writeBe32(this, 4, encPlain0.size)
            writeBe16(this, 8, clear1.size); writeBe32(this, 10, encPlain1.size)
        }
        val senc = fullBox("senc", 0, 0x02, concat(byteArrayOf(0, 0, 0, 1), iv, subBuf))

        fun buildMoov(offset: Int): ByteArray {
            val stco = fullBox("stco", 0, 0, ByteArray(8).apply { writeBe32(this, 0, 1); writeBe32(this, 4, offset) })
            return box("moov", box("trak", box("mdia", box("minf", box("stbl", concat(stsd, stsz, stsc, stco, senc))))))
        }
        val probe = buildMoov(0)
        val moov = buildMoov(probe.size + 8)
        val file = concat(moov, box("mdat", sampleCipher))
        val plan = CencMp4Parser.parseMoov(moov, 0L) as CencMp4Plan.Decrypted
        val got = decryptSampleSpan(plan, file, moov.size + 8, sampleCipher.size)
        assertArrayEquals(samplePlain, got)

        // 2. Fragmented MP4 containing mvex must stay Passthrough.
        val fragMoov = box("moov", concat(box("trak", box("mdia", box("minf", box("stbl", stsd)))), box("mvex", ByteArray(8))))
        assertEquals(CencMp4Plan.Passthrough, CencMp4Parser.parseMoov(fragMoov, 0L))
    }

    @Test
    fun parseMoovRejectsOversizedUniformStszAndTruncatedOrOversizedStz2WithoutOomOrBoundsCrash() {
        val stsd = fullBox("stsd", 0, 0, concat(byteArrayOf(0, 0, 0, 1), buildEncryptedAudioEntry("mp4a", ByteArray(0), ivSize = 8)))
        val stco = fullBox("stco", 0, 0, ByteArray(8).apply { writeBe32(this, 0, 1); writeBe32(this, 4, 512) })
        val stsc = fullBox("stsc", 0, 0, ByteArray(16).apply {
            writeBe32(this, 0, 1); writeBe32(this, 4, 1); writeBe32(this, 8, 1); writeBe32(this, 12, 1)
        })

        // 1. Uniform stsz declaring 2B+ samples inside a tiny moov must fail safely to Passthrough without OOM.
        val bombStsz = fullBox("stsz", 0, 0, ByteArray(8).apply {
            writeBe32(this, 0, 1024)
            writeBe32(this, 4, Int.MAX_VALUE)
        })
        val bombMoov = box("moov", box("trak", box("mdia", box("minf", box("stbl", concat(stsd, bombStsz, stsc, stco))))))
        assertEquals(CencMp4Plan.Passthrough, CencMp4Parser.parseMoov(bombMoov, 0L))

        // 2. Truncated stz2 tables across all supported widths (4, 8, 16, 32) and invalid widths must return Passthrough.
        for ((fieldSize, count, bodyBytes) in listOf(
            Triple(4, 5, 2),   // needs 3 bytes ((5+1)/2), given 2
            Triple(8, 5, 4),   // needs 5 bytes, given 4
            Triple(16, 3, 5),  // needs 6 bytes, given 5
            Triple(32, 2, 7),  // needs 8 bytes, given 7
            Triple(12, 5, 8),  // unsupported field size
        )) {
            val stz2Body = ByteArray(8 + bodyBytes).apply {
                this[3] = fieldSize.toByte()
                writeBe32(this, 4, count)
            }
            val badStz2 = fullBox("stz2", 0, 0, stz2Body)
            val badMoov = box("moov", box("trak", box("mdia", box("minf", box("stbl", concat(stsd, badStz2, stsc, stco))))))
            assertEquals("Expected Passthrough for truncated/invalid stz2 fieldSize=$fieldSize", CencMp4Plan.Passthrough, CencMp4Parser.parseMoov(badMoov, 0L))
        }

        // 3. Valid 4-bit stz2 with odd sample count (3 samples -> 2 packed bytes) still parses and decrypts cleanly.
        val s0 = ByteArray(10) { (0x10 + it).toByte() }
        val s1 = ByteArray(12) { (0x20 + it).toByte() }
        val s2 = ByteArray(8) { (0x30 + it).toByte() }
        val constIv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val constStsd = fullBox("stsd", 0, 0, concat(byteArrayOf(0, 0, 0, 1), buildEncryptedAudioEntry("mp4a", ByteArray(0), ivSize = 0, constIv = constIv)))
        val validStz2 = fullBox("stz2", 0, 0, ByteArray(10).apply {
            this[3] = 4
            writeBe32(this, 4, 3)
            this[8] = ((10 shl 4) or 12).toByte()
            this[9] = (8 shl 4).toByte()
        })
        val validStsc = fullBox("stsc", 0, 0, ByteArray(16).apply {
            writeBe32(this, 0, 1); writeBe32(this, 4, 1); writeBe32(this, 8, 3); writeBe32(this, 12, 1)
        })
        fun buildStz2Moov(offset: Int): ByteArray {
            val co = fullBox("stco", 0, 0, ByteArray(8).apply { writeBe32(this, 0, 1); writeBe32(this, 4, offset) })
            return box("moov", box("trak", box("mdia", box("minf", box("stbl", concat(constStsd, validStz2, validStsc, co))))))
        }
        val probe = buildStz2Moov(0)
        val moov = buildStz2Moov(probe.size + 8)
        val encryptedSamples = concat(aesCtr(key, constIv, s0), aesCtr(key, constIv, s1), aesCtr(key, constIv, s2))
        val file = concat(moov, box("mdat", encryptedSamples))
        val plan = CencMp4Parser.parseMoov(moov, 0L) as CencMp4Plan.Decrypted
        assertArrayEquals(concat(s0, s1, s2), decryptSampleSpan(plan, file, moov.size + 8, encryptedSamples.size))
    }

    @Test
    fun parseMoovRejectsTruncatedOrIncompleteSencWithoutPatchingTrackHeaders() {
        val stsd = fullBox("stsd", 0, 0, concat(byteArrayOf(0, 0, 0, 1), buildEncryptedAudioEntry("mp4a", ByteArray(0), ivSize = 8)))
        val stsz = fullBox("stsz", 0, 0, ByteArray(16).apply {
            writeBe32(this, 0, 0); writeBe32(this, 4, 2); writeBe32(this, 8, 16); writeBe32(this, 12, 16)
        })
        val stsc = fullBox("stsc", 0, 0, ByteArray(16).apply {
            writeBe32(this, 0, 1); writeBe32(this, 4, 1); writeBe32(this, 8, 2); writeBe32(this, 12, 1)
        })
        val stco = fullBox("stco", 0, 0, ByteArray(8).apply { writeBe32(this, 0, 1); writeBe32(this, 4, 512) })
        val iv0 = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

        fun moovWithSenc(flags: Int, sencBody: ByteArray): ByteArray {
            val senc = fullBox("senc", 0, flags, sencBody)
            return box("moov", box("trak", box("mdia", box("minf", box("stbl", concat(stsd, stsz, stsc, stco, senc))))))
        }

        // 1. Sample IV truncated (declares 2 samples with 8-byte IV each, only 1 IV + 3 bytes provided)
        assertEquals(
            CencMp4Plan.Passthrough,
            CencMp4Parser.parseMoov(moovWithSenc(0, concat(byteArrayOf(0, 0, 0, 2), iv0, byteArrayOf(1, 2, 3))), 0L),
        )
        // 2. Subsample table truncated mid-entry
        val truncatedSub = ByteArray(2 + 4).apply { writeBe16(this, 0, 1); writeBe16(this, 2, 4) } // missing 2 bytes of encBytes
        assertEquals(
            CencMp4Plan.Passthrough,
            CencMp4Parser.parseMoov(moovWithSenc(0x02, concat(byteArrayOf(0, 0, 0, 1), iv0, truncatedSub)), 0L),
        )
        // 3. senc declares fewer entries than encrypted sampleCount
        assertEquals(
            CencMp4Plan.Passthrough,
            CencMp4Parser.parseMoov(moovWithSenc(0, concat(byteArrayOf(0, 0, 0, 1), iv0)), 0L),
        )
    }
}
