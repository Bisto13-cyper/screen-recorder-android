package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.CustomMode
import com.bisto.screenrecorder.core.CustomModes
import com.bisto.screenrecorder.core.PinHash
import com.bisto.screenrecorder.core.Quality
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.Resolution
import com.bisto.screenrecorder.core.StoragePolicy
import com.bisto.screenrecorder.core.applyTo
import com.bisto.screenrecorder.core.customModeFrom
import com.bisto.screenrecorder.editor.GifEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class V3CoreTest {

    // ---- CustomModes ----

    private fun sampleMode(id: String = "m1", name: String = "Boss fight") = CustomMode(
        id = id,
        name = name,
        audioSource = AudioSource.INTERNAL.name,
        resolution = Resolution.P720.name,
        fps = 60,
        quality = Quality.BALANCED.name,
        countdownSec = 5,
        overlayEnabled = true,
        facecamEnabled = true,
        touchIndicatorEnabled = true,
        watermarkEnabled = true,
        watermarkText = "@me",
        watermarkPosition = "TOP_LEFT",
        micGain = 1.25f,
        internalGain = 0.5f,
    )

    @Test
    fun customModesRoundTrip() {
        val modes = listOf(sampleMode(), sampleMode(id = "m2", name = "Quiet"))
        assertEquals(modes, CustomModes.decode(CustomModes.encode(modes)))
        assertEquals(emptyList<CustomMode>(), CustomModes.decode(CustomModes.encode(emptyList())))
    }

    @Test
    fun customModesRoundTripQuotesUnicodeAndEscapes() {
        val tricky = sampleMode(
            name = "Quote \"and\" back\\slash\nnewline\ttab",
        ).copy(watermarkText = "تسجيل 🎮 — café ☕")
        val decoded = CustomModes.decode(CustomModes.encode(listOf(tricky)))
        assertEquals(listOf(tricky), decoded)
    }

    @Test
    fun customModesDecodeCorruptInput() {
        assertEquals(emptyList<CustomMode>(), CustomModes.decode(null))
        assertEquals(emptyList<CustomMode>(), CustomModes.decode(""))
        assertEquals(emptyList<CustomMode>(), CustomModes.decode("not json at all"))
        assertEquals(emptyList<CustomMode>(), CustomModes.decode("[{\"id\":\"a\""))
        assertEquals(emptyList<CustomMode>(), CustomModes.decode("[]"))
        assertEquals(emptyList<CustomMode>(), CustomModes.decode("[1,2,3]"))
    }

    @Test
    fun customModesDecodeSkipsBadEntriesKeepsGood() {
        val good = CustomModes.encode(listOf(sampleMode())).removeSurrounding("[", "]")
        val json = "[" +
            "{\"id\":123,\"name\":\"wrong type\"}," +
            "{\"name\":\"missing id\"}," +
            "{\"id\":\"  \",\"name\":\"blank id\"}," +
            "{\"id\":\"bad\",\"name\":\"bad fps\",\"fps\":\"fast\"}," +
            good + "," +
            "{\"id\":\"m1\",\"name\":\"duplicate id dropped\"}" +
            "]"
        val decoded = CustomModes.decode(json)
        assertEquals(1, decoded.size)
        assertEquals("Boss fight", decoded[0].name)
    }

    @Test
    fun customModesDecodeDefaultsAndClamps() {
        val decoded = CustomModes.decode(
            "[{\"id\":\"x\",\"name\":\"Minimal\",\"fps\":9999,\"countdownSec\":-3,\"micGain\":99}]"
        )
        assertEquals(1, decoded.size)
        val mode = decoded[0]
        assertEquals(240, mode.fps)
        assertEquals(0, mode.countdownSec)
        assertEquals(10f, mode.micGain)
        // Missing optional fields get defaults.
        assertEquals(AudioSource.BOTH.name, mode.audioSource)
        assertEquals(true, mode.overlayEnabled)
        assertEquals(false, mode.watermarkEnabled)
        assertEquals("", mode.watermarkText)
    }

    @Test
    fun customModeFromAndApplyTo() {
        val settings = RecordingSettings(
            audioSource = AudioSource.MICROPHONE,
            resolution = Resolution.P480,
            fps = 24,
            quality = Quality.LOW,
            countdownSec = 10,
            overlayEnabled = false,
            facecamEnabled = true,
            micGain = 1.5f,
            internalGain = 0.25f,
        )
        val mode = customModeFrom(
            name = "Slides",
            id = "slides",
            settings = settings,
            touch = true,
            watermarkEnabled = true,
            watermarkText = "draft",
            watermarkPosition = "BOTTOM_LEFT",
        )
        assertEquals("MICROPHONE", mode.audioSource)
        assertEquals(true, mode.touchIndicatorEnabled)
        assertEquals("BOTTOM_LEFT", mode.watermarkPosition)

        val applied = mode.applyTo(RecordingSettings())
        assertEquals(AudioSource.MICROPHONE, applied.audioSource)
        assertEquals(Resolution.P480, applied.resolution)
        assertEquals(24, applied.fps)
        assertEquals(Quality.LOW, applied.quality)
        assertEquals(10, applied.countdownSec)
        assertEquals(false, applied.overlayEnabled)
        assertEquals(true, applied.facecamEnabled)
        assertEquals(1.5f, applied.micGain)
        assertEquals(0.25f, applied.internalGain)
    }

    @Test
    fun customModeApplyToUnknownEnumsKeepBase() {
        val base = RecordingSettings()
        val weird = sampleMode().copy(
            audioSource = "TELEPATHY",
            resolution = "P9999",
            quality = "ULTRA",
        )
        val applied = weird.applyTo(base)
        assertEquals(base.audioSource, applied.audioSource)
        assertEquals(base.resolution, applied.resolution)
        assertEquals(base.quality, applied.quality)
        // Known fields still apply.
        assertEquals(60, applied.fps)
    }

    // ---- PinHash ----

    @Test
    fun pinHashVerifyAndWrongPin() {
        val salt = PinHash.newSalt()
        val hash = PinHash.hash("1234", salt)
        assertEquals(64, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(PinHash.verify("1234", salt, hash))
        assertFalse(PinHash.verify("1235", salt, hash))
        assertFalse(PinHash.verify("", salt, hash))
        assertFalse(PinHash.verify("1234", salt, ""))
        assertFalse(PinHash.verify("1234", "", hash))
    }

    @Test
    fun pinHashSaltChangesHash() {
        val saltA = PinHash.newSalt()
        val saltB = PinHash.newSalt()
        assertEquals(32, saltA.length) // 16 bytes hex
        assertNotEquals(saltA, saltB)
        assertNotEquals(PinHash.hash("1234", saltA), PinHash.hash("1234", saltB))
        // Same salt + PIN is deterministic (that's what verify relies on).
        assertEquals(PinHash.hash("1234", saltA), PinHash.hash("1234", saltA))
        // A hash made under one salt does not verify under another.
        assertFalse(PinHash.verify("1234", saltB, PinHash.hash("1234", saltA)))
    }

    // ---- StoragePolicy ----

    private val dayMs = 24L * 60 * 60 * 1000
    private val now = 100 * dayMs

    private fun item(name: String, size: Long, ageDays: Long) =
        StoragePolicy.Item(name, size, now - ageDays * dayMs)

    @Test
    fun storageTotalAndLargest() {
        val items = listOf(
            item("a.mp4", 100, 1),
            item("b.mp4", 300, 2),
            item("c.mp4", 200, 3),
            item("neg.mp4", -50, 4),
        )
        assertEquals(600L, StoragePolicy.totalBytes(items))
        assertEquals(0L, StoragePolicy.totalBytes(emptyList()))
        assertEquals(
            listOf("b.mp4", "c.mp4"),
            StoragePolicy.largest(items, 2).map { it.name },
        )
        assertEquals(4, StoragePolicy.largest(items, 99).size)
        assertEquals(emptyList<StoragePolicy.Item>(), StoragePolicy.largest(items, 0))
        assertEquals(emptyList<StoragePolicy.Item>(), StoragePolicy.largest(items, -1))
    }

    @Test
    fun storageAutoDeleteByAge() {
        val items = listOf(
            item("old.mp4", 10, 40),
            item("edge.mp4", 10, 30), // exactly 30 days old: not *older* than 30
            item("new.mp4", 10, 1),
        )
        val selected = StoragePolicy.selectForAutoDelete(
            items, olderThanDays = 30, keepLastN = null, nowMs = now, favorites = emptySet(),
        )
        assertEquals(listOf("old.mp4"), selected.map { it.name })
    }

    @Test
    fun storageAutoDeleteKeepLastN() {
        val items = listOf(
            item("newest.mp4", 10, 0),
            item("middle.mp4", 10, 5),
            item("oldest.mp4", 10, 9),
        )
        val selected = StoragePolicy.selectForAutoDelete(
            items, olderThanDays = null, keepLastN = 2, nowMs = now, favorites = emptySet(),
        )
        assertEquals(listOf("oldest.mp4"), selected.map { it.name })

        val all = StoragePolicy.selectForAutoDelete(
            items, olderThanDays = null, keepLastN = 0, nowMs = now, favorites = emptySet(),
        )
        assertEquals(3, all.size)
    }

    @Test
    fun storageAutoDeleteUnionOfBothRules() {
        val items = listOf(
            item("recent1.mp4", 10, 0),
            item("recent2.mp4", 10, 1),
            item("recent3.mp4", 10, 2), // beyond keepLastN=2, but young
            item("ancient.mp4", 10, 90), // old, also beyond keepLastN
        )
        val selected = StoragePolicy.selectForAutoDelete(
            items, olderThanDays = 30, keepLastN = 2, nowMs = now, favorites = emptySet(),
        )
        // Oldest first.
        assertEquals(listOf("ancient.mp4", "recent3.mp4"), selected.map { it.name })
    }

    @Test
    fun storageAutoDeleteFavoritesAlwaysProtected() {
        val items = listOf(
            item("fav-old.mp4", 10, 90),
            item("plain-old.mp4", 10, 80),
            item("new.mp4", 10, 0),
        )
        val selected = StoragePolicy.selectForAutoDelete(
            items, olderThanDays = 30, keepLastN = 0, nowMs = now,
            favorites = setOf("fav-old.mp4"),
        )
        assertEquals(listOf("plain-old.mp4", "new.mp4"), selected.map { it.name })
    }

    @Test
    fun storageAutoDeleteFavoritesDoNotConsumeKeepSlots() {
        val items = listOf(
            item("fav-new.mp4", 10, 0),
            item("plain1.mp4", 10, 1),
            item("plain2.mp4", 10, 2),
        )
        // keepLastN=2 ranks only non-favorites, so both plain items are
        // kept even though the favorite is the newest overall.
        val selected = StoragePolicy.selectForAutoDelete(
            items, olderThanDays = null, keepLastN = 2, nowMs = now,
            favorites = setOf("fav-new.mp4"),
        )
        assertEquals(emptyList<StoragePolicy.Item>(), selected)
    }

    @Test
    fun storageAutoDeleteDisabledRules() {
        val items = listOf(item("old.mp4", 10, 365))
        assertTrue(
            StoragePolicy.selectForAutoDelete(items, null, null, now, emptySet()).isEmpty()
        )
        assertTrue(
            StoragePolicy.selectForAutoDelete(items, -1, null, now, emptySet()).isEmpty()
        )
        assertTrue(
            StoragePolicy.selectForAutoDelete(emptyList(), 0, 0, now, emptySet()).isEmpty()
        )
    }

    @Test
    fun storageShouldWarnFreeSpace() {
        assertTrue(StoragePolicy.shouldWarnFreeSpace(100, 1000))
        assertFalse(StoragePolicy.shouldWarnFreeSpace(1000, 1000)) // at threshold: no warn
        assertFalse(StoragePolicy.shouldWarnFreeSpace(2000, 1000))
        assertFalse(StoragePolicy.shouldWarnFreeSpace(0, 0)) // disabled
        assertTrue(StoragePolicy.shouldWarnFreeSpace(-1, 1000)) // unknown counts as empty
    }

    // ---- GifEncoder ----

    private fun solidFrame(width: Int, height: Int, argb: Int) =
        IntArray(width * height) { argb }

    @Test
    fun gifHeaderTrailerAndLoopExtension() {
        val encoder = GifEncoder(4, 3, delayCs = 10)
        encoder.addFrame(solidFrame(4, 3, 0xFFFF0000.toInt()))
        val gif = encoder.finish()

        assertEquals("GIF89a", String(gif, 0, 6, Charsets.US_ASCII))
        // Logical screen size, little-endian.
        assertEquals(4, gif[6].toInt() and 0xFF)
        assertEquals(3, gif[8].toInt() and 0xFF)
        assertTrue(String(gif, Charsets.US_ASCII).contains("NETSCAPE2.0"))
        assertEquals(0x3B, gif[gif.size - 1].toInt() and 0xFF)
        assertEquals(1, encoder.frameCount)
        // finish() is idempotent.
        assertTrue(gif.contentEquals(encoder.finish()))
    }

    @Test
    fun gifTwoFramesDifferentColorsParseAsBlocks() {
        val width = 16
        val height = 16
        val encoder = GifEncoder(width, height, delayCs = 25)
        encoder.addFrame(solidFrame(width, height, 0xFFFF0000.toInt())) // red
        // Half green, half blue.
        encoder.addFrame(
            IntArray(width * height) { i ->
                if (i % width < width / 2) 0xFF00FF00.toInt() else 0xFF0000FF.toInt()
            }
        )
        val gif = encoder.finish()
        val parsed = parseGifBlocks(gif)

        assertEquals(2, parsed.frameCount)
        assertEquals(listOf(25, 25), parsed.delaysCs)
        // First frame: 1 palette color; second: 2. Table sizes are
        // powers of two, at least 2.
        assertEquals(listOf(2, 2), parsed.localTableSizes)
        assertTrue(parsed.minCodeSizes.all { it in 2..8 })
        // Solid frames compress to far less than raw pixels.
        assertTrue(gif.size < width * height)
    }

    @Test
    fun gifGradientFrameQuantizesTo256Colors() {
        val width = 64
        val height = 64
        val encoder = GifEncoder(width, height, delayCs = 10)
        encoder.addFrame(
            IntArray(width * height) { i ->
                val x = i % width
                val y = i / width
                (0xFF shl 24) or (x * 4 shl 16) or (y * 4 shl 8) or ((x + y) * 2)
            }
        )
        val gif = encoder.finish()
        val parsed = parseGifBlocks(gif)
        assertEquals(1, parsed.frameCount)
        assertEquals(listOf(256), parsed.localTableSizes)
        assertEquals(listOf(8), parsed.minCodeSizes)
        assertEquals(0x3B, gif[gif.size - 1].toInt() and 0xFF)
    }

    @Test
    fun gifLzwDecodesBackToExpectedPixels() {
        // Regression guard for LZW code-size widening timing: a stream
        // that widens one entry too early still parses as blocks but
        // decodes to garbage / truncated pixels in real decoders.
        val width = 16
        val height = 16
        val encoder = GifEncoder(width, height, delayCs = 10)
        encoder.addFrame(solidFrame(width, height, 0xFFFF0000.toInt()))
        encoder.addFrame(
            IntArray(width * height) { i ->
                if (i % width < width / 2) 0xFF00FF00.toInt() else 0xFF0000FF.toInt()
            }
        )
        // Gradient: >256 colors, exercises 8-bit codes and widening to 12.
        val big = GifEncoder(64, 64, delayCs = 10)
        big.addFrame(
            IntArray(64 * 64) { i ->
                val x = i % 64
                val y = i / 64
                (0xFF shl 24) or (x * 4 shl 16) or (y * 4 shl 8) or ((x + y) * 2)
            }
        )

        val parsed = parseGifBlocks(encoder.finish())
        val frame0 = lzwDecode(parsed.frameData[0].first, parsed.frameData[0].second)
        assertEquals(width * height, frame0.size)
        assertTrue(frame0.all { it == frame0[0] })

        val frame1 = lzwDecode(parsed.frameData[1].first, parsed.frameData[1].second)
        assertEquals(width * height, frame1.size)
        val left = frame1.filterIndexed { i, _ -> i % width < width / 2 }.toSet()
        val right = frame1.filterIndexed { i, _ -> i % width >= width / 2 }.toSet()
        assertEquals(1, left.size)
        assertEquals(1, right.size)
        assertNotEquals(left.first(), right.first())

        val bigParsed = parseGifBlocks(big.finish())
        val bigFrame = lzwDecode(bigParsed.frameData[0].first, bigParsed.frameData[0].second)
        assertEquals(64 * 64, bigFrame.size)
        assertTrue(bigFrame.all { it in 0 until 256 })
    }

    /** Reference GIF LZW decoder: (minCodeSize, compressed bytes) -> indices. */
    private fun lzwDecode(minCodeSize: Int, data: ByteArray): List<Int> {
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        var bitPos = 0
        fun readCode(size: Int): Int {
            var value = 0
            for (i in 0 until size) {
                val byte = data[bitPos / 8].toInt() and 0xFF
                value = value or (((byte shr (bitPos % 8)) and 1) shl i)
                bitPos++
            }
            return value
        }

        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        var table = mutableMapOf<Int, List<Int>>()
        fun resetTable() {
            table = (0 until clearCode).associateWith { listOf(it) }.toMutableMap()
            codeSize = minCodeSize + 1
            nextCode = eoiCode + 1
        }
        resetTable()

        val out = mutableListOf<Int>()
        var prev: List<Int>? = null
        while (bitPos + codeSize <= data.size * 8) {
            val code = readCode(codeSize)
            when {
                code == clearCode -> {
                    resetTable()
                    prev = null
                }
                code == eoiCode -> return out
                prev == null -> {
                    val entry = table.getValue(code)
                    out += entry
                    prev = entry
                }
                else -> {
                    val entry = table[code] ?: if (code == nextCode) {
                        prev + prev.first()
                    } else {
                        fail("bad LZW code $code (nextCode=$nextCode)")
                        emptyList()
                    }
                    out += entry
                    if (nextCode < 4096) {
                        table[nextCode] = prev + entry.first()
                        nextCode++
                        if (nextCode == (1 shl codeSize) && codeSize < 12) codeSize++
                    }
                    prev = entry
                }
            }
        }
        fail("LZW stream ended without EOI code")
        return out
    }

    @Test
    fun gifRejectsBadInput() {
        try {
            GifEncoder(0, 10, 10)
            fail("zero width should throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val encoder = GifEncoder(4, 4, 10)
        try {
            encoder.addFrame(IntArray(3))
            fail("short frame should throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        encoder.addFrame(solidFrame(4, 4, 0xFF000000.toInt()))
        encoder.finish()
        try {
            encoder.addFrame(solidFrame(4, 4, 0xFF000000.toInt()))
            fail("addFrame after finish should throw")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    // ---- Rough GIF block parser (structure only, no LZW decoding) ----

    private class ParsedGif(
        val frameCount: Int,
        val delaysCs: List<Int>,
        val localTableSizes: List<Int>,
        val minCodeSizes: List<Int>,
        /** Per frame: (LZW min code size, compressed data bytes). */
        val frameData: List<Pair<Int, ByteArray>>,
    )

    private fun parseGifBlocks(gif: ByteArray): ParsedGif {
        fun byteAt(i: Int): Int {
            assertTrue("unexpected end of GIF at $i", i < gif.size)
            return gif[i].toInt() and 0xFF
        }
        fun shortAt(i: Int): Int = byteAt(i) or (byteAt(i + 1) shl 8)

        assertEquals("GIF89a", String(gif, 0, 6, Charsets.US_ASCII))
        var pos = 6
        val packed = byteAt(pos + 4) // LSD packed field
        pos += 7
        if (packed and 0x80 != 0) {
            pos += 3 * (1 shl ((packed and 0x07) + 1)) // global color table
        }

        var frames = 0
        val delays = mutableListOf<Int>()
        val tableSizes = mutableListOf<Int>()
        val minCodeSizes = mutableListOf<Int>()
        val frameData = mutableListOf<Pair<Int, ByteArray>>()

        fun skipSubBlocks(start: Int): Int {
            var p = start
            while (true) {
                val size = byteAt(p)
                p++
                if (size == 0) return p
                p += size
                assertTrue("sub-block overruns GIF", p <= gif.size)
            }
        }

        fun collectSubBlocks(start: Int): Pair<ByteArray, Int> {
            val collected = mutableListOf<Byte>()
            var p = start
            while (true) {
                val size = byteAt(p)
                p++
                if (size == 0) return collected.toByteArray() to p
                for (i in 0 until size) collected += gif[p + i]
                p += size
                assertTrue("sub-block overruns GIF", p <= gif.size)
            }
        }

        while (true) {
            when (val marker = byteAt(pos)) {
                0x3B -> { // trailer
                    assertEquals("trailer must be last byte", gif.size - 1, pos)
                    return ParsedGif(frames, delays, tableSizes, minCodeSizes, frameData)
                }
                0x21 -> { // extension
                    val label = byteAt(pos + 1)
                    if (label == 0xF9) { // graphic control: delay at +4
                        delays += shortAt(pos + 4)
                    }
                    pos = skipSubBlocks(pos + 2)
                }
                0x2C -> { // image descriptor
                    frames++
                    val imagePacked = byteAt(pos + 9)
                    pos += 10
                    if (imagePacked and 0x80 != 0) {
                        val tableSize = 1 shl ((imagePacked and 0x07) + 1)
                        tableSizes += tableSize
                        pos += 3 * tableSize
                    } else {
                        tableSizes += 0
                    }
                    val minCodeSize = byteAt(pos)
                    minCodeSizes += minCodeSize
                    pos++
                    val (data, afterData) = collectSubBlocks(pos)
                    frameData += minCodeSize to data
                    pos = afterData
                }
                else -> fail("unknown GIF block marker 0x${marker.toString(16)} at $pos")
            }
        }
    }
}
