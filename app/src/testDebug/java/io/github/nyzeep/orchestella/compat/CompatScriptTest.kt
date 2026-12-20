package io.github.nyzeep.orchestella.compat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatScriptTest {
    @Test fun sourceIsDataNotShellSyntax() {
        val sample = "print('你好 > foo | wc')\nprint(\"b\")"
        val encoded = requireNotNull(CompatScript.writeCommand(sample))
        val prefix = "writehex ${CompatScript.PATH} "
        assertTrue(encoded.startsWith(prefix))
        val payload = encoded.removePrefix(prefix)
        assertTrue(payload.matches(Regex("[0-9A-Fa-f]+")))
        assertArrayEquals(sample.toByteArray(), payload.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    }

    @Test fun boundsAreInBytesAndFitOneProtocolFrame() {
        val max = "汉".repeat(633) + "a"
        val command = requireNotNull(CompatScript.writeCommand(max))
        assertTrue(CompatProtocol.encode(command) != null)
        assertNull(CompatScript.writeCommand(max + "b"))
        assertNull(CompatScript.writeCommand("\n\t"))
        assertNull(CompatScript.writeCommand("x\u0000y"))
        assertNull(CompatScript.writeCommand("\ud800"))
    }
}
