package io.github.nyzeep.orchestella

import java.io.BufferedInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32

/** One foreground terminal, one read-only directory, no TCP listener or stored access token.
 * The client can request only a listing or the current bytes of a document. */
internal class GuestFolderBridge(
    source: InputStream,
    sink: OutputStream,
    private val check: () -> Unit,
) {
    private val input = BufferedInputStream(source)
    private val out = DataOutputStream(sink)

    fun start(): String {
        val bytes = AGENT.toByteArray(Charsets.US_ASCII)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        // No file name or document data gets interpreted by the login shell.
        val cmd = "exec /usr/bin/env -i PATH=/usr/bin:/bin /usr/bin/python3 -ISu -c '" +
            "import sys,tty,hashlib;tty.setraw(0);print(\"\\nOEF6:\"+\"BOOT\");" +
            "exec(\"def exact(n):\\n b=bytearray()\\n while len(b)<n:\\n  p=sys.stdin.buffer.read(n-len(b))" +
            "\\n  if not p: raise EOFError\\n  b+=p\\n return bytes(b)\");" +
            "s=exact(${bytes.size});hashlib.sha256(s).hexdigest()==\"$digest\" or sys.exit(1);exec(s)'\r"
        check()
        out.write(cmd.toByteArray(Charsets.US_ASCII))
        out.flush()
        var budget = 16384
        while (true) {
            val line = line(minOf(4096, budget))
            budget -= line.length + 1
            if (line == "OEF6:BOOT") break
            if (budget <= 0) throw IOException()
        }
        check()
        out.write(bytes)
        out.flush()
        val path = line(96).removePrefix("OEF6:")
        if (!path.matches(Regex("/tmp/oe-[a-z0-9_]{8}/phone"))) throw IOException()
        return path
    }

    private fun line(limit: Int): String {
        val text = StringBuilder()
        repeat(limit) {
            when (val b = input.read()) {
                -1 -> throw IOException()
                10 -> return text.toString().removeSuffix("\r")
                else -> text.append(b.toChar())
            }
        }
        throw IOException()
    }

    /** One block in flight bounds memory even when a Linux reader is paused. */
    fun serve(open: (Boolean, String) -> InputStream) {
        val buf = ByteArray(32768)
        while (true) {
            check()
            val request = line(8192).split(' ', limit = 3)
            if (request.size != 3 || request[0] != "OEF6" || request[1] !in setOf("ls", "cat")) throw IOException()
            val raw = Base64.getDecoder().decode(request[2])
            val path = raw.decodeToString(throwOnInvalidSequence = true)
            val source = try {
                PhoneFolder.components(path)
                check()
                open(request[1] == "ls", path)
            } catch (_: IOException) {
                check()
                out.writeInt(-1)
                out.flush()
                continue
            }
            source.use {
                while (true) {
                    check()
                    val n = it.read(buf)
                    check()
                    if (n < 0) break
                    if (n == 0) throw IOException()
                    out.writeInt(n)
                    out.writeInt(CRC32().apply { update(buf, 0, n) }.value.toInt())
                    out.write(buf, 0, n)
                    out.flush()
                    when (line(16)) {
                        "OEF6:ACK" -> Unit
                        "OEF6:SKIP" -> break // e.g. the Linux reader piped one block to head.
                        else -> throw IOException()
                    }
                }
            }
            out.writeInt(0)
            out.flush()
        }
    }

    companion object {
        private val AGENT = """
            import base64,os,select,signal,socket,struct,tempfile,zlib
            client = r'''#!/usr/bin/python3 -I
            import os,signal,socket,sys,struct
            signal.signal(signal.SIGPIPE,signal.SIG_DFL)
            args=sys.argv[1:]
            if not (args and args[0] in ("ls","cat") and (len(args)==2 or args==["ls"])):
                sys.exit("usage: phone ls [dir] | phone cat file")
            path=args[1] if len(args)==2 else ""
            with socket.socket(socket.AF_UNIX) as conn:
                conn.connect(os.path.join(os.path.dirname(os.path.abspath(__file__)),"pipe"))
                conn.sendall(args[0].encode()+b" "+path.encode("utf-8"))
                conn.shutdown(socket.SHUT_WR)
                with conn.makefile("rb") as f:
                    while True:
                        size=struct.unpack("!i",f.read(4))[0]
                        if size==0: break
                        if not 0<size<=32768: sys.exit("unavailable file or directory")
                        payload=f.read(size)
                        if len(payload)!=size: sys.exit("incomplete data")
                        sys.stdout.buffer.write(payload)
            '''
            def stop(*args): raise SystemExit(0)
            signal.signal(signal.SIGHUP,stop)
            signal.signal(signal.SIGTERM,stop)
            os.umask(0o077)
            with tempfile.TemporaryDirectory(prefix="oe-",dir="/tmp") as root, socket.socket(socket.AF_UNIX) as server:
                path=root+"/phone"
                with open(path,"x") as f: f.write(client)
                os.chmod(path,0o700)
                server.bind(root+"/pipe")
                server.listen(2)
                print("OEF6:"+path)
                while True:
                    if 0 in select.select([0,server],[],[])[0]: break
                    with server.accept()[0] as conn:
                        conn.settimeout(15)
                        try:
                            with conn.makefile("rb") as request:
                                command,sep,arg=request.read(4097).partition(b" ")
                        except OSError: continue
                        if not sep or command not in (b"ls",b"cat") or len(arg)>4092: continue
                        print("OEF6",command.decode(),base64.b64encode(arg).decode())
                        while True:
                            header=exact(4)
                            size=struct.unpack("!i",header)[0]
                            if size in (-1,0):
                                try: conn.sendall(header)
                                except OSError: pass
                                break
                            if not 0<size<=32768: raise ValueError()
                            crc=struct.unpack("!I",exact(4))[0]
                            data=exact(size)
                            if zlib.crc32(data)!=crc: raise ValueError()
                            try: conn.sendall(header+data)
                            except OSError: print("OEF6:SKIP")
                            else: print("OEF6:ACK")
        """.trimIndent()
    }
}
