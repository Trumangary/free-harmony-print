package com.example.freeharmonyprint

import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Brother / Lenovo host-based laser encoder.
 *
 * The protocol implementation follows the independently developed brlaser
 * project (https://github.com/pdewacht/brlaser), GPL-2.0-or-later.
 * It generates PJL + PCL framing and the Brother proprietary compressed
 * raster stream that DCP-7080 / M7400 Pro class printers accept on port 9100.
 */
object BrotherGdiEncoder {

    private const val ESC = 0x1B
    private const val MAX_BLOCK_SIZE = 16350
    private const val LINES_PER_BAND = 64
    private const val MAX_EDITS = 254

    data class PageParams(
        val resolution: Int = 300,
        val paper: String = "A4",
        val economode: Boolean = false,
        val copies: Int = 1
    )

    data class RasterPage(val lines: List<ByteArray>)

    fun encodeJob(
        pages: List<RasterPage>,
        params: PageParams = PageParams(),
        jobName: String = "FreeHarmonyPrint"
    ): ByteArray {
        val out = ByteArrayOutputStream()
        repeat(128) { out.write(0) }
        val name = sanitize(jobName)
        writeAscii(out, "\u001B%-12345X@PJL\n")
        writeAscii(out, "@PJL JOB NAME=\"$name\"\n")
        for (page in pages) {
            writePageHeader(out, params)
            writeRaster(out, page)
        }
        writeAscii(out, "\u001B%-12345X@PJL\n")
        writeAscii(out, "@PJL EOJ NAME=\"$name\"\n")
        writeAscii(out, "\u001B%-12345X\n")
        return out.toByteArray()
    }

    private fun sanitize(value: String): String = buildString {
        for (c in value) {
            append(if (c.code < 32 || c.code >= 127 || c == '"' || c == '\\') ' ' else c)
        }
    }

    private fun writeAscii(out: ByteArrayOutputStream, value: String) {
        out.write(value.toByteArray(Charsets.US_ASCII))
    }

    private fun writePageHeader(out: ByteArrayOutputStream, p: PageParams) {
        writeAscii(out, "\u001B%-12345X@PJL\n")
        if (p.resolution != 1200) {
            writeAscii(out, "@PJL SET RAS1200MODE = FALSE\n")
            writeAscii(out, "@PJL SET RESOLUTION = ${p.resolution}\n")
        } else {
            writeAscii(out, "@PJL SET RAS1200MODE = TRUE\n")
            writeAscii(out, "@PJL SET RESOLUTION = 600\n")
        }
        writeAscii(out, "@PJL SET ECONOMODE = ${if (p.economode) "ON" else "OFF"}\n")
        writeAscii(out, "@PJL SET SOURCETRAY = Auto\n")
        writeAscii(out, "@PJL SET MEDIATYPE = PLAIN\n")
        writeAscii(out, "@PJL SET PAPER = ${p.paper}\n")
        writeAscii(out, "@PJL SET PAGEPROTECT = AUTO\n")
        writeAscii(out, "@PJL SET ORIENTATION = PORTRAIT\n")
        writeAscii(out, "@PJL ENTER LANGUAGE = PCL\n")
        out.write(ESC)
        out.write('E'.code)
        writeAscii(out, "\u001B&l${maxOf(1, p.copies)}X")
    }

    private fun writeRaster(out: ByteArrayOutputStream, page: RasterPage) {
        val source = page.lines
        if (source.isEmpty()) return
        val lineSize = source[0].size
        val block = Block()
        var reference = ByteArray(lineSize)

        System.arraycopy(source[0], 0, reference, 0, lineSize)
        block.addLine(encodeAbsolute(reference))
        writeAscii(out, "\u001B*b1030m")

        for (i in 1 until source.size) {
            val line = source[i]
            val encoded = if (i % LINES_PER_BAND == 0) {
                block.flush(out)
                encodeAbsolute(line)
            } else {
                val diff = encodeDifferential(line, reference)
                if (!block.canFit(diff.size)) {
                    block.flush(out)
                    encodeAbsolute(line)
                } else {
                    diff
                }
            }
            block.addLine(encoded)
            reference = line.copyOf()
        }
        block.flush(out)
        writeAscii(out, "1030M\u000C")
    }

    private class Block {
        private val lines = ArrayList<ByteArray>()
        private var lineBytes = 0

        fun canFit(size: Int): Boolean = lineBytes + size < MAX_BLOCK_SIZE

        fun addLine(line: ByteArray) {
            lineBytes += line.size
            lines.add(line)
        }

        fun flush(out: ByteArrayOutputStream) {
            if (lines.isEmpty()) return
            out.write((lineBytes + 2).toString().toByteArray(Charsets.US_ASCII))
            out.write('w'.code)
            out.write(0)
            out.write(lines.size and 0xFF)
            for (line in lines) out.write(line, 0, line.size)
            lines.clear()
            lineBytes = 0
        }
    }

    private fun allZeros(line: ByteArray): Boolean {
        for (b in line) if (b.toInt() != 0) return false
        return true
    }

    /** Absolute encoding: used for the first line of a band. */
    fun encodeAbsolute(line: ByteArray): ByteArray {
        if (allZeros(line)) return byteArrayOf(0xFF.toByte())
        val buffer = ByteArrayOutputStream(line.size + 16)
        buffer.write(1)
        writeSubstitute(buffer, 0, line, 0, line.size)
        val result = buffer.toByteArray()
        result[0] = 1
        return result
    }

    /** Differential encoding against the previous raster line. */
    fun encodeDifferential(line: ByteArray, reference: ByteArray): ByteArray {
        if (allZeros(line)) return byteArrayOf(0xFF.toByte())
        val buffer = ByteArrayOutputStream(line.size + 16)
        buffer.write(0)
        var edits = 0
        var pos = 0
        var end = line.size
        while (end > 0 && line[end - 1] == reference[end - 1]) end--

        while (pos < end) {
            var skipped = 0
            while (pos + skipped < end && line[pos + skipped] == reference[pos + skipped]) skipped++
            pos += skipped
            if (pos >= end) break

            if (++edits == MAX_EDITS) {
                writeSubstitute(buffer, skipped, line, pos, end - pos)
                break
            }

            val s = substituteLength(line, reference, pos, end)
            if (s > 0) {
                writeSubstitute(buffer, skipped, line, pos, s)
                pos += s
            } else {
                val r = repeatLength(line, pos, end)
                if (r >= 2) {
                    writeRepeat(buffer, skipped, r, line[pos].toInt() and 0xFF)
                    pos += r
                } else {
                    writeSubstitute(buffer, skipped, line, pos, 1)
                    pos += 1
                }
            }
        }

        val result = buffer.toByteArray()
        result[0] = edits.toByte()
        return result
    }

    private fun substituteLength(line: ByteArray, ref: ByteArray, start: Int, end: Int): Int {
        if (start >= end) return 0
        var it1 = start
        var it2 = start
        var next1 = start + 1
        var next2 = start + 1
        var prev1 = start
        while (next1 < end) {
            if (line[it1] == ref[it2] && line[next1] == ref[next2]) return it1 - start
            if (line[it1] == line[next1] && line[it1] == line[prev1]) return prev1 - start
            prev1 = it1
            it1 = next1
            it2 = next2
            next1++
            next2++
        }
        return end - start
    }

    private fun repeatLength(line: ByteArray, start: Int, end: Int): Int {
        if (start >= end) return 0
        val value = line[start]
        var i = start + 1
        while (i < end && line[i] == value) i++
        return i - start
    }

    private fun writeSubstitute(out: ByteArrayOutputStream, offset: Int, data: ByteArray, start: Int, length: Int) {
        if (length <= 0) return
        val count = length - 1
        val offsetLow = min(offset, 15)
        val countLow = min(count, 7)
        out.write((offsetLow shl 3) or countLow)
        writeOverflow(out, offset - 15)
        writeOverflow(out, count - 7)
        for (i in start until start + length) out.write(data[i].toInt() and 0xFF)
    }

    private fun writeRepeat(out: ByteArrayOutputStream, offset: Int, count: Int, value: Int) {
        val c = count - 2
        val offsetLow = min(offset, 3)
        val countLow = min(c, 31)
        out.write(0x80 or (offsetLow shl 5) or countLow)
        writeOverflow(out, offset - 3)
        writeOverflow(out, c - 31)
        out.write(value)
    }

    private fun writeOverflow(out: ByteArrayOutputStream, value: Int) {
        if (value < 0) return
        var v = value
        while (v >= 255) {
            out.write(255)
            v -= 255
        }
        out.write(v)
    }
}
