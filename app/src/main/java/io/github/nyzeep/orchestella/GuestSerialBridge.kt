package io.github.nyzeep.orchestella

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.zip.CRC32

/** One private terminal transports a bounded sequence of binary USB transfers.
 * The foreground shell is never used. Only the owning guest user can open the slave. */
internal class GuestSerialBridge(input: InputStream, private val output: OutputStream) {
    private val input = BufferedInputStream(input)
    private var sequence = 0L

    fun start(): String {
        send(PREPARE)
        var budget = 4096
        while (budget > 0) {
            val line = readLine(minOf(1024, budget))
            budget -= line.length + 1
            if (line == "OEUSB:READY") {
                send(PROGRAM)
                val receipt = readLine(64)
                if (!receipt.matches(Regex("OEUSB:/dev/pts/[0-9]{1,8}"))) throw IOException()
                return receipt.removePrefix("OEUSB:")
            }
        }
        throw IOException()
    }

    fun exchange(fromDevice: ByteArray): ByteArray {
        require(fromDevice.size <= 512)
        val id = sequence++
        send(pack(id, fromDevice) + "\n")
        return unpack(id, readLine(760))
    }

    private fun send(text: String) {
        output.write(text.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun readLine(limit: Int): String {
        val text = StringBuilder()
        repeat(limit) {
            when (val next = input.read()) {
                -1 -> throw IOException()
                10 -> return text.toString()
                13 -> Unit
                else -> text.append(next.toChar())
            }
        }
        throw IOException()
    }

    companion object {
        private const val PREPARE = "exec /bin/sh -c 'stty -echo -echonl icanon icrnl || exit 1; " +
            "printf \"\\n%s%s\\n\" OEUSB: READY; exec /usr/bin/env -i PATH=/usr/bin:/bin /bin/sh -s 2>/dev/null'\r"

        // No interpolation: the guest program is fixed. Any short, malformed or
        // out-of-sequence reply closes this private channel before the next write.
        private val PROGRAM = """exec /usr/bin/python3 -IBu -c '
            |import os,tty,sys,base64,zlib,select
            |m,s=os.openpty()
            |os.fchmod(s,0o600)
            |tty.setraw(s)
            |os.set_blocking(m,False)
            |print("OEUSB:"+os.ttyname(s))
            |i=0
            |while True:
            |    line=sys.stdin.buffer.readline(761)
            |    if not line or len(line)>760 or not line.endswith(b"\n"): break
            |    n,c,p=line[:-1].split(b":",2)
            |    b=base64.b64decode(p,validate=True)
            |    if int(n)!=i or len(b)>512 or zlib.crc32(b)!=int(c): break
            |    if b and os.write(m,b)!=len(b): break
            |    a=os.read(m,512) if select.select([m],[],[],0)[0] else b""
            |    print("%d:%d:%s"%(i,zlib.crc32(a),base64.b64encode(a).decode("ascii")))
            |    i+=1
            |'
            |""".trimMargin()

        private fun checksum(data: ByteArray) = CRC32().apply { update(data) }.value

        internal fun pack(sequence: Long, data: ByteArray) =
            "$sequence:${checksum(data)}:${Base64.getEncoder().encodeToString(data)}"

        internal fun unpack(sequence: Long, line: String): ByteArray {
            val fields = line.split(':', limit = 3)
            if (fields.size != 3 || fields[0] != sequence.toString() || fields[2].length > 684) throw IOException()
            val data = try { Base64.getDecoder().decode(fields[2]) } catch (_: IllegalArgumentException) { throw IOException() }
            if (data.size > 512 || pack(sequence, data) != line) throw IOException()
            return data
        }
    }
}
