package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.model.GraphicEqNodeList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class GraphicEqFileTest {
    private fun parse(text: String) = GraphicEqFile.parse(text)

    @Test
    fun parsesAnAutoEqLine() {
        val parsed = parse("GraphicEQ: 20 0.0; 1000 6.0; 20000 -3.5;")
        val nodes = (parsed as GraphicEqFile.Parsed.Ok).nodes
        assertEquals(3, nodes.size)
        assertEquals(20.0, nodes[0].freq, 1e-9)
        assertEquals(6.0, nodes[1].gain, 1e-9)
        assertEquals(-3.5, nodes[2].gain, 1e-9)
    }

    @Test
    fun readsAnEqualizerApoConfigAroundTheCurve() {
        val text = "Preamp: -6 dB\r\n# a comment\r\nGraphicEQ: 100 4; 200 -2\r\nDevice: speakers"
        val nodes = (parse(text) as GraphicEqFile.Parsed.Ok).nodes
        assertEquals(2, nodes.size)
    }

    @Test
    fun skipsTheByteOrderMark() {
        val parsed = parse("\uFEFFGraphicEQ: 100 1;")
        assertTrue(parsed is GraphicEqFile.Parsed.Ok)
    }

    @Test
    fun refusesAWrongFileWhole() {
        assertTrue(parse("Preamp: -6 dB") is GraphicEqFile.Parsed.Error)
        assertTrue(parse("GraphicEQ:") is GraphicEqFile.Parsed.Error)
        assertTrue(parse("GraphicEQ: 100 four;") is GraphicEqFile.Parsed.Error)
        assertTrue(parse("GraphicEQ: 100 1; nonsense;") is GraphicEqFile.Parsed.Error)
    }

    @Test
    fun refusesOutOfRangeEntries() {
        // Outside what the app can store
        assertTrue(parse("GraphicEQ: 30000 1;") is GraphicEqFile.Parsed.Error)
        assertTrue(parse("GraphicEQ: 100 60;") is GraphicEqFile.Parsed.Error)
    }

    @Test
    fun takesWhatMatchEqCanStore() {
        // Match EQ cuts 30 dB and lowers the curve by up to 12 dB more; the
        // node editor takes 0 Hz (port 55e9ed2a)
        val parsed = parse("GraphicEQ: 0 -42.2; 24000 48;")
        assertTrue(parsed is GraphicEqFile.Parsed.Ok)
    }

    @Test
    fun refusesMoreThanTheNodeLimit() {
        val many = (1..GraphicEqFile.MAX_NODES + 1).joinToString("; ") { "$it 0" }
        val parsed = parse("GraphicEQ: $many;")
        val error = parsed as GraphicEqFile.Parsed.Error
        assertEquals(GraphicEqFile.Reason.TOO_MANY_NODES, error.reason)
        assertEquals((GraphicEqFile.MAX_NODES + 1).toString(), error.entry)
    }

    @Test
    fun readStopsAtTheSizeLimit() {
        val big = ByteArray(GraphicEqFile.MAX_BYTES + 1) { 'x'.code.toByte() }
        assertNull(GraphicEqFile.read(ByteArrayInputStream(big)))
        val ok = "x".repeat(GraphicEqFile.MAX_BYTES).toByteArray()
        assertEquals(GraphicEqFile.MAX_BYTES, GraphicEqFile.read(ByteArrayInputStream(ok))!!.length)
    }

    @Test
    fun formatWritesTheBareLine() {
        val nodes = GraphicEqNodeList()
        nodes.deserialize("GraphicEQ: 100 2; 200 -1;")
        assertEquals("GraphicEQ: 100 2; 200 -1\n", GraphicEqFile.format(nodes))
    }

    @Test
    fun anExportRoundTrips() {
        val nodes = GraphicEqNodeList()
        nodes.deserialize("GraphicEQ: 20 0; 1000 6.5; 20000 -3.25;")
        val reparsed = parse(GraphicEqFile.format(nodes))
        val back = (reparsed as GraphicEqFile.Parsed.Ok).nodes
        assertEquals(nodes.size, back.size)
        for (i in nodes.indices) {
            assertEquals(nodes[i].freq, back[i].freq, 1e-6)
            assertEquals(nodes[i].gain, back[i].gain, 1e-6)
        }
    }
}
