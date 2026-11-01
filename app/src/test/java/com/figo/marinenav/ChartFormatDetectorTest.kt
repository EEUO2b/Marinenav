package com.figo.marinenav

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class ChartFormatDetectorTest {

    private fun tempFile(name: String, bytes: ByteArray): File {
        val f = File.createTempFile(name.replace('.', '_'), null)
        f.deleteOnExit()
        f.writeBytes(bytes)
        return File(f.parentFile, name).also { it.deleteOnExit() }.also { target ->
            f.renameTo(target)
        }
    }

    @Test
    fun detectsMbtilesByContent() {
        val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(48)
        val f = tempFile("test.mbtiles", header)
        assertEquals(ChartKind.MBTILES, ChartFormatDetector.detectByContent(f))
        assertEquals(ChartKind.MBTILES, ChartFormatDetector.detect(f))
    }

    @Test
    fun detectsPlainS57ByIso8211() {
        // En-tête ISO 8211 fictif : caractère de contrôle 0x1E puis "DSID"
        val bytes = byteArrayOf(0x1E) + "00130DSID".toByteArray(Charsets.ISO_8859_1) + ByteArray(40)
        val f = tempFile("US5CA12M.000", bytes)
        assertEquals(ChartKind.S57_PLAIN, ChartFormatDetector.detectByContent(f))
        assertEquals(ChartKind.S57_PLAIN, ChartFormatDetector.detect(f))
    }

    @Test
    fun detectsOesencByExtension() {
        val f = tempFile("FR430.oesenc", ByteArray(64) { 0x55 })
        assertEquals(ChartKind.OESENC, ChartFormatDetector.detect(f))
        val u = tempFile("chart.oesu", ByteArray(64) { 0x55 })
        assertEquals(ChartKind.OESENC, ChartFormatDetector.detect(u))
    }

    @Test
    fun unknownContentIsUnknown() {
        val f = tempFile("random.bin", "hello world this is not a chart".toByteArray())
        assertEquals(ChartKind.UNKNOWN, ChartFormatDetector.detectByContent(f))
    }

    @Test
    fun readsChartinfoTxt() {
        val dir = createTempDir()
        File(dir, "FR430.oesenc").writeBytes(ByteArray(64) { 0x55 })
        File(dir, "Chartinfo.txt").writeText("CHART_NAME=FR430\nEDITION=2\nUPDATE=12\n")
        val info = ChartFormatDetector.readOesencInfo(File(dir, "FR430.oesenc"))
        assertEquals("FR430", info?.chartName)
        assertEquals("2", info?.edition)
        assertEquals("12", info?.update)
        // Sans Chartinfo.txt : null
        val dir2 = createTempDir()
        File(dir2, "X.oesenc").writeBytes(ByteArray(8))
        assertEquals(null, ChartFormatDetector.readOesencInfo(File(dir2, "X.oesenc")))
    }
}
