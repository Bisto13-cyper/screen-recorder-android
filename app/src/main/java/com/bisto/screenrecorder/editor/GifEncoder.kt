package com.bisto.screenrecorder.editor

import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin animated GIF89a encoder: no Android, no native code, so
 * it runs in plain JVM unit tests and anywhere else.
 *
 * Usage:
 * ```
 * val encoder = GifEncoder(width = 480, height = 854, delayCs = 10)
 * frames.forEach { encoder.addFrame(it) } // ARGB IntArray, width*height
 * val gifBytes = encoder.finish()
 * ```
 *
 * Each frame gets its own local color table of at most 256 colors,
 * chosen by median-cut quantization over a sample of the frame, and is
 * LZW-compressed. The animation loops forever (NETSCAPE2.0, count 0)
 * and every frame uses the constructor's [delayCs] (centiseconds;
 * note many decoders clamp very small delays, so 2 cs is the practical
 * floor for ~50 fps, 10 cs = 10 fps).
 *
 * Limits / behavior:
 * - Alpha is composited over black; there is no transparency support.
 * - One frame is processed at a time and only the compressed output is
 *   retained, so memory is roughly the finished GIF plus a few
 *   frame-sized buffers — but the whole GIF is returned as one
 *   [ByteArray], so very long/large exports should downscale frames
 *   and/or cap the frame count before encoding.
 * - [addFrame] requires at least `width * height` pixels (extra pixels
 *   are ignored) and throws after [finish]. [finish] is idempotent.
 *   Finishing with zero frames yields a header-only GIF (no image),
 *   which most decoders reject — always add at least one frame.
 */
class GifEncoder(
    private val width: Int,
    private val height: Int,
    delayCs: Int,
) {
    private val frameDelayCs: Int = delayCs.coerceIn(0, 0xFFFF)
    private val out = ByteArrayOutputStream()
    private var finishedBytes: ByteArray? = null

    /** Number of frames added so far. */
    var frameCount: Int = 0
        private set

    init {
        require(width in 1..0xFFFF) { "width must be in 1..65535, was $width" }
        require(height in 1..0xFFFF) { "height must be in 1..65535, was $height" }
        writeHeader()
    }

    /** Add one frame of ARGB pixels (row-major, at least width*height). */
    fun addFrame(pixels: IntArray) {
        check(finishedBytes == null) { "addFrame() called after finish()" }
        val pixelCount = width * height
        require(pixels.size >= pixelCount) {
            "frame has ${pixels.size} pixels, need $pixelCount (${width}x$height)"
        }

        val palette = medianCutPalette(pixels, pixelCount)
        val indices = mapToPalette(pixels, pixelCount, palette)
        writeFrame(palette, indices)
        frameCount++
    }

    /** Append the trailer and return the complete GIF. Idempotent. */
    fun finish(): ByteArray {
        finishedBytes?.let { return it }
        out.write(TRAILER)
        val bytes = out.toByteArray()
        finishedBytes = bytes
        return bytes
    }

    // ---- GIF structure ----

    private fun writeHeader() {
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        // Logical Screen Descriptor: no global color table.
        writeShortLE(width)
        writeShortLE(height)
        out.write(0x70) // color resolution 8 bits, no GCT
        out.write(0) // background color index (unused without GCT)
        out.write(0) // pixel aspect ratio (square)
        // NETSCAPE2.0 looping extension, loop count 0 = forever.
        out.write(0x21)
        out.write(0xFF)
        out.write(11)
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(3)
        out.write(1)
        writeShortLE(0)
        out.write(0)
    }

    private fun writeFrame(palette: IntArray, indices: IntArray) {
        // Graphic Control Extension: delay only, no transparency/disposal.
        out.write(0x21)
        out.write(0xF9)
        out.write(4)
        out.write(0)
        writeShortLE(frameDelayCs)
        out.write(0) // transparent color index (unused)
        out.write(0) // block terminator

        // Local color table size is a power of two >= palette size.
        var tableSize = 2
        var tableBits = 0 // stored value: table size = 2^(tableBits+1)
        while (tableSize < palette.size) {
            tableSize = tableSize shl 1
            tableBits++
        }

        // Image Descriptor with local color table.
        out.write(0x2C)
        writeShortLE(0) // left
        writeShortLE(0) // top
        writeShortLE(width)
        writeShortLE(height)
        out.write(0x80 or tableBits)
        for (i in 0 until tableSize) {
            val rgb = if (i < palette.size) palette[i] else 0
            out.write((rgb shr 16) and 0xFF)
            out.write((rgb shr 8) and 0xFF)
            out.write(rgb and 0xFF)
        }

        // LZW minimum code size: enough bits for the palette indices,
        // at least 2 per the GIF spec.
        val minCodeSize = maxOf(2, 32 - Integer.numberOfLeadingZeros(palette.size - 1))
        out.write(minCodeSize)
        writeSubBlocks(lzwEncode(indices, minCodeSize))
        out.write(0) // block terminator
    }

    private fun writeShortLE(value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }

    private fun writeSubBlocks(data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val chunk = minOf(255, data.size - offset)
            out.write(chunk)
            out.write(data, offset, chunk)
            offset += chunk
        }
    }

    // ---- Quantization (median cut) ----

    /** ARGB -> RGB, alpha composited over black. */
    private fun rgbOf(argb: Int): Int {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha == 0xFF) return argb and 0xFFFFFF
        if (alpha == 0) return 0
        val r = ((argb shr 16) and 0xFF) * alpha / 255
        val g = ((argb shr 8) and 0xFF) * alpha / 255
        val b = (argb and 0xFF) * alpha / 255
        return (r shl 16) or (g shl 8) or b
    }

    /**
     * Up to 256 palette colors (0xRRGGBB) for this frame. The palette is
     * built from a strided sample of at most [MAX_SAMPLES] pixels so a
     * full-resolution frame stays cheap; unsampled colors are mapped to
     * their nearest palette entry in [mapToPalette].
     */
    private fun medianCutPalette(pixels: IntArray, pixelCount: Int): IntArray {
        val step = maxOf(1, (pixelCount + MAX_SAMPLES - 1) / MAX_SAMPLES)
        val sample = ArrayList<Int>(minOf(pixelCount, MAX_SAMPLES))
        var i = 0
        while (i < pixelCount) {
            sample += rgbOf(pixels[i])
            i += step
        }

        val distinct = sample.toHashSet()
        if (distinct.size <= MAX_COLORS) {
            return distinct.sorted().toIntArray()
        }

        val boxes = mutableListOf(Box(sample))
        while (boxes.size < MAX_COLORS) {
            // Split the box with the widest channel range (ties: most pixels).
            var bestIndex = -1
            var bestRange = 0
            var bestCount = 0
            for ((index, box) in boxes.withIndex()) {
                if (box.colors.size < 2 || box.maxRange == 0) continue
                if (box.maxRange > bestRange ||
                    (box.maxRange == bestRange && box.colors.size > bestCount)
                ) {
                    bestIndex = index
                    bestRange = box.maxRange
                    bestCount = box.colors.size
                }
            }
            if (bestIndex < 0) break
            val (lower, upper) = boxes.removeAt(bestIndex).split()
            boxes += lower
            boxes += upper
        }
        return IntArray(boxes.size) { boxes[it].averageColor() }
    }

    /** A median-cut box: sampled colors plus their per-channel ranges. */
    private class Box(val colors: List<Int>) {
        private val ranges = IntArray(3) // R, G, B ranges
        val maxRange: Int
        private val splitChannel: Int

        init {
            var minR = 255; var maxR = 0
            var minG = 255; var maxG = 0
            var minB = 255; var maxB = 0
            for (rgb in colors) {
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                if (r < minR) minR = r; if (r > maxR) maxR = r
                if (g < minG) minG = g; if (g > maxG) maxG = g
                if (b < minB) minB = b; if (b > maxB) maxB = b
            }
            ranges[0] = maxR - minR
            ranges[1] = maxG - minG
            ranges[2] = maxB - minB
            splitChannel = ranges.indices.maxByOrNull { ranges[it] } ?: 0
            maxRange = ranges[splitChannel]
        }

        /** Split at the median along the widest channel. */
        fun split(): Pair<Box, Box> {
            val shift = 16 - splitChannel * 8
            val sorted = colors.sortedBy { (it shr shift) and 0xFF }
            val mid = sorted.size / 2
            return Box(sorted.subList(0, mid)) to Box(sorted.subList(mid, sorted.size))
        }

        fun averageColor(): Int {
            var sumR = 0L; var sumG = 0L; var sumB = 0L
            for (rgb in colors) {
                sumR += (rgb shr 16) and 0xFF
                sumG += (rgb shr 8) and 0xFF
                sumB += rgb and 0xFF
            }
            val n = colors.size
            val r = (sumR / n).toInt()
            val g = (sumG / n).toInt()
            val b = (sumB / n).toInt()
            return (r shl 16) or (g shl 8) or b
        }
    }

    /**
     * Map every pixel to its nearest palette index. A 15-bit (5/5/5)
     * cache bounds the nearest-color searches to 32768 per frame no
     * matter how many distinct colors the frame has; the cache key's
     * bucket center is the color actually matched, so the added error
     * is at most 4/255 per channel.
     */
    private fun mapToPalette(pixels: IntArray, pixelCount: Int, palette: IntArray): IntArray {
        val indices = IntArray(pixelCount)
        if (palette.size == 1) return indices // all zeros
        val cache = IntArray(1 shl 15) { -1 }
        for (i in 0 until pixelCount) {
            val rgb = rgbOf(pixels[i])
            val r5 = (rgb shr 19) and 0x1F
            val g5 = (rgb shr 11) and 0x1F
            val b5 = (rgb shr 3) and 0x1F
            val key = (r5 shl 10) or (g5 shl 5) or b5
            var index = cache[key]
            if (index < 0) {
                index = nearestIndex(palette, expand5(r5), expand5(g5), expand5(b5))
                cache[key] = index
            }
            indices[i] = index
        }
        return indices
    }

    private fun expand5(value: Int): Int = (value shl 3) or (value shr 2)

    private fun nearestIndex(palette: IntArray, r: Int, g: Int, b: Int): Int {
        var best = 0
        var bestDistance = Int.MAX_VALUE
        for ((index, rgb) in palette.withIndex()) {
            val dr = r - ((rgb shr 16) and 0xFF)
            val dg = g - ((rgb shr 8) and 0xFF)
            val db = b - (rgb and 0xFF)
            val distance = dr * dr + dg * dg + db * db
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
                if (distance == 0) break
            }
        }
        return best
    }

    // ---- LZW ----

    /**
     * GIF-variant LZW: codes packed LSB-first, code size grows from
     * minCodeSize+1 up to 12 bits, dictionary resets with a clear code
     * when it fills (4096 entries).
     */
    private fun lzwEncode(indices: IntArray, minCodeSize: Int): ByteArray {
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        val writer = BitWriter()

        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        // (prefix, nextIndex) -> code; prefix < 4096, index < 256.
        val dictionary = HashMap<Int, Int>()

        writer.write(clearCode, codeSize)
        var prefix = indices[0]
        for (i in 1 until indices.size) {
            val next = indices[i]
            val key = (prefix shl 8) or next
            val existing = dictionary[key]
            if (existing != null) {
                prefix = existing
                continue
            }
            writer.write(prefix, codeSize)
            if (nextCode < MAX_CODES) {
                dictionary[key] = nextCode
                nextCode++
                // The decoder adds entries one code behind the encoder,
                // so widen only once the code just assigned no longer
                // fits in the current size (nextCode - 1 == 2^codeSize).
                // Widening one entry earlier desyncs the bit stream.
                if (nextCode > (1 shl codeSize) && codeSize < MAX_CODE_SIZE) {
                    codeSize++
                }
            } else {
                writer.write(clearCode, codeSize)
                dictionary.clear()
                codeSize = minCodeSize + 1
                nextCode = eoiCode + 1
            }
            prefix = next
        }
        writer.write(prefix, codeSize)
        writer.write(eoiCode, codeSize)
        return writer.toByteArray()
    }

    /** Packs codes LSB-first into bytes, as GIF requires. */
    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var buffer = 0
        private var bits = 0

        fun write(code: Int, codeSize: Int) {
            buffer = buffer or (code shl bits)
            bits += codeSize
            while (bits >= 8) {
                out.write(buffer and 0xFF)
                buffer = buffer ushr 8
                bits -= 8
            }
        }

        fun toByteArray(): ByteArray {
            if (bits > 0) out.write(buffer and 0xFF)
            return out.toByteArray()
        }
    }

    private companion object {
        const val TRAILER = 0x3B
        const val MAX_COLORS = 256
        const val MAX_SAMPLES = 65_536
        const val MAX_CODE_SIZE = 12
        const val MAX_CODES = 1 shl MAX_CODE_SIZE // 4096
    }
}
