package io.github.nyzeep.orchestella

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32

/** One foreground terminal and one directory. No TCP listener or stored access token.
 * The optional create capability is supplied only after separate user consent. */
internal class GuestFolderBridge(
    source: InputStream,
    sink: OutputStream,
    private val check: () -> Unit,
) {
    private val input = DataInputStream(BufferedInputStream(source))
    private val out = DataOutputStream(sink)
    @Volatile private var progress = 0L

    /** Idle shares may wait for commands. An incomplete request, provider access
     * or per-row acknowledgement must still make progress. */
    fun stalled(now: Long = System.nanoTime()): Boolean {
        val last = progress
        return last != 0L && now - last > 30_000_000_000L
    }

    var mountPoint: String? = null
        private set

    fun start(mountSource: String = "", writing: Boolean = false): String {
        val capability = if (writing) "True" else "False"
        val bytes = "$mountSource\ncan_create=$capability\n$AGENT".toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        // No file name or document data gets interpreted by the login shell.
        val cmd = "exec /usr/bin/env -i PATH=/usr/bin:/bin /usr/bin/python3 -ISu -c '" +
            "import sys,tty,hashlib;tty.setraw(0);print(\"\\nOEF6:\"+\"BOOT\");" +
            "exec(\"def exact(n):\\n b=bytearray()\\n while len(b)<n:\\n  p=sys.stdin.buffer.read(n-len(b))" +
            "\\n  if not p: raise EOFError\\n  b+=p\\n return bytes(b)\");" +
            "n=${bytes.size};s=bytearray();more=\"OEF6:MORE\";" +
            "exec(\"while len(s)<n:\\n if s: print(more)\\n s+=exact(min($FRAME,n-len(s)))\");" +
            "hashlib.sha256(s).hexdigest()==\"$digest\" or sys.exit(1);exec(s)'\r"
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
        // The UML secondary serial line can stop delivering input if its 4 KiB
        // receive ring throttles, even if the entire previous write was received.
        // Wait for the remote consumer during bootstrap as well as for file data.
        for (offset in bytes.indices step FRAME) {
            check()
            if (offset > 0 && line(16) != "OEF6:MORE") throw IOException()
            out.write(bytes, offset, minOf(FRAME, bytes.size - offset))
            out.flush()
        }
        val response = line(96)
        if (!response.startsWith("OEF6:")) throw IOException()
        val path = response.removePrefix("OEF6:").removeSuffix(" mounted")
        if (!path.matches(Regex("/tmp/oe-[a-z0-9_]{8}/phone"))) throw IOException()
        if (response.endsWith(" mounted")) mountPoint = path.removeSuffix("phone") + "files"
        return path
    }

    private fun line(limit: Int): String {
        val text = StringBuilder()
        repeat(limit) {
            when (val b = input.read()) {
                -1 -> throw IOException()
                10 -> return text.toString().removeSuffix("\r")
                else -> {
                    if (text.isEmpty()) progress = System.nanoTime()
                    text.append(b.toChar())
                }
            }
        }
        throw IOException()
    }

    private fun reply(code: Int) {
        check()
        progress = System.nanoTime()
        out.writeInt(code)
        out.flush()
    }

    /** Receive the whole bounded upload before touching SAF. Each positive reply grants
     * exactly one row, then the sender must explicitly commit the checked transfer. */
    private fun receive(path: String, size: Int, digest: String): ByteArray? {
        val bytes = ByteArray(size)
        var ack = 1
        for (offset in bytes.indices step FRAME) {
            reply(ack++)
            input.readFully(bytes, offset, minOf(FRAME, size - offset))
        }
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(path.toByteArray())
        hash.update(0)
        if (Base64.getEncoder().encodeToString(hash.digest(bytes)) != digest) return null
        reply(ack)
        return when (line(16)) {
            "OEF6:COMMIT" -> bytes
            "OEF6:SKIP" -> null
            else -> throw IOException()
        }
    }

    /** One block in flight bounds memory even when a Linux reader is paused. */
    fun serve(
        create: ((String, ByteArray) -> Unit)? = null,
        mountedRead: ((String, Long?, Int) -> InputStream)? = null,
        open: (Boolean, String) -> InputStream,
    ) {
        val buf = ByteArray(FRAME)
        val header = ByteBuffer.wrap(buf)
        var attempts = MAX_FILES
        var remaining = MAX_TOTAL
        while (true) {
            check()
            progress = 0L
            val request = line(FRAME).split(' ', limit = 5)
            if (request.size < 3 || request[0] != "OEF6") throw IOException()
            val op = request[1]
            val fields = when (op) {
                "ls", "cat", "stat" -> 3
                "put", "read" -> 5
                else -> throw IOException()
            }
            if (request.size != fields) throw IOException()
            val raw = try {
                Base64.getDecoder().decode(request[2])
            } catch (_: IllegalArgumentException) {
                throw IOException()
            }
            val path = raw.decodeToString(throwOnInvalidSequence = true)
            try {
                PhoneFolder.components(path)
                if (op == "put" && path.isEmpty()) throw IOException()
            } catch (_: IOException) {
                reply(-1)
                continue
            }
            if (op == "put") {
                val size = request[3].toIntOrNull() ?: throw IOException()
                if (create == null) {
                    reply(READ_ONLY)
                } else if (attempts <= 0 || size !in 0..minOf(MAX_FILE, remaining)) {
                    reply(LIMIT)
                } else {
                    val bytes = receive(path, size, request[4])
                    if (bytes == null) {
                        reply(-1)
                        continue
                    }
                    check()
                    // Also charge failed provider calls: they can leave a new document.
                    attempts--
                    remaining -= size
                    val status = try {
                        create(path, bytes)
                        0
                    } catch (_: FileAlreadyExistsException) {
                        EXISTS
                    } catch (_: IOException) {
                        UNVERIFIED
                    }
                    reply(status)
                }
                continue
            }
            val source = try {
                check()
                when (op) {
                    "stat" -> mountedRead?.invoke(path, null, 0) ?: throw IOException()
                    "read" -> {
                        val offset = request[3].toLongOrNull() ?: throw IOException()
                        val count = request[4].toIntOrNull() ?: throw IOException()
                        if (offset < 0 || count !in 0..MAX_READ) throw IOException()
                        mountedRead?.invoke(path, offset, count) ?: throw IOException()
                    }
                    else -> open(op == "ls", path)
                }
            } catch (_: FileNotFoundException) {
                reply(-1)
                continue
            } catch (_: IOException) {
                reply(if (op == "stat" || op == "read") UNVERIFIED else -1)
                continue
            }
            val status = source.use {
                while (true) {
                    check()
                    val n = try {
                        it.read(buf, HEADER, BODY)
                    } catch (_: IOException) {
                        return@use -1
                    }
                    check()
                    if (n < 0) break
                    if (n == 0) throw IOException()
                    header.putInt(0, n)
                    header.putInt(4, CRC32().apply { update(buf, HEADER, n) }.value.toInt())
                    progress = System.nanoTime()
                    out.write(buf, 0, HEADER + n)
                    out.flush()
                    when (line(16)) {
                        "OEF6:ACK" -> Unit
                        "OEF6:SKIP" -> break // e.g. the Linux reader piped one block to head.
                        else -> throw IOException()
                    }
                }
                0
            }
            reply(status)
        }
    }

    companion object {
        internal const val FRAME = 2048
        private const val HEADER = 8
        internal const val BODY = FRAME - HEADER
        internal const val MAX_FILE = 4 * 1024 * 1024
        internal const val MAX_TOTAL = 16 * 1024 * 1024
        internal const val MAX_FILES = 32
        internal const val MAX_READ = 128 * 1024
        private const val READ_ONLY = -2
        private const val EXISTS = -3
        private const val UNVERIFIED = -4
        private const val LIMIT = -5
        private val AGENT = """
            import base64,errno,os,select,signal,socket,struct,tempfile,zlib
            client = r'''#!/usr/bin/python3 -I
            import os,signal,socket,sys,struct,time
            signal.signal(signal.SIGPIPE,signal.SIG_DFL)
            args=sys.argv[1:]
            if not (args and args[0] in ("ls","cat","put","version") and (len(args)==2 or args==["ls"])):
                sys.exit("phone ls [dir] | phone cat file | phone put NEW_FILE < local_file\n"
                         "       phone version FILE < local_file  (create and print a new sibling path)")
            name=args[1] if len(args)==2 else ""
            version=args[0]=="version"
            if version:
                leaf=os.path.basename(name)
                if not leaf or leaf.startswith(".") or leaf!=leaf.strip(): sys.exit("invalid name")
                stem,suffix=os.path.splitext(name)
                name=stem+time.strftime(".v%Y%m%d-%H%M%S-")+os.urandom(4).hex()+suffix
                args[0]="put"
            path=name.encode("utf-8")
            if len(path)>1440: sys.exit("path too long")
            data=sys.stdin.buffer.read($MAX_FILE+1) if args[0]=="put" else b""
            if len(data)>$MAX_FILE: sys.exit("maximum upload is 4 MiB")
            errors={$READ_ONLY:"read-only share",$EXISTS:"name already exists",
                $UNVERIFIED:"could not verify the new file. Check the destination before retrying",
                $LIMIT:"share limit reached", -1:"unavailable file or directory"}
            with socket.socket(socket.AF_UNIX) as conn:
                try:
                    conn.connect(os.path.join(os.path.dirname(os.path.abspath(__file__)),"pipe"))
                    conn.sendall(struct.pack("!3sHI",args[0].encode(),len(path),len(data))+path)
                    conn.sendall(data)
                    with conn.makefile("rb") as f:
                        while True:
                            size=struct.unpack("!i",f.read(4))[0]
                            if size==0: break
                            if size in errors: sys.exit(errors[size])
                            if not 0<size<=$BODY or args[0]=="put": raise ValueError()
                            payload=f.read(size)
                            if len(payload)!=size: raise ValueError()
                            sys.stdout.buffer.write(payload)
                except (OSError,ValueError,struct.error): sys.exit("share interrupted. Check the destination")
            if version: print(name)
            '''
            def upload(conn,arg,data):
                digest=hashlib.sha256(arg+b"\0")
                digest.update(data)
                print("OEF6 put",base64.b64encode(arg).decode(),len(data),base64.b64encode(digest.digest()).decode())
                ack=1
                for offset in range(0,len(data),$FRAME):
                    status=struct.unpack("!i",exact(4))[0]
                    if status<0: return status
                    if status!=ack: raise ValueError()
                    row=memoryview(data)[offset:offset+$FRAME]
                    while row:
                        sent=os.write(1,row)
                        if sent<=0: raise EOFError()
                        row=row[sent:]
                    ack+=1
                status=struct.unpack("!i",exact(4))[0]
                if status<0: return status
                if status!=ack: raise ValueError()
                print("OEF6:SKIP" if conn is not None and select.select([conn],[],[],0)[0] else "OEF6:COMMIT")
                return struct.unpack("!i",exact(4))[0]
            def create(arg,data):
                status=upload(None,arg,data)
                if status:
                    code={$EXISTS:errno.EEXIST,$READ_ONLY:errno.EROFS,$LIMIT:errno.ENOSPC}.get(status,errno.EIO)
                    raise OSError(code,"create rejected")
            def download(op,arg,offset=None,count=None,conn=None):
                extra=() if offset is None else (offset,count)
                print("OEF6",op,base64.b64encode(arg).decode(),*extra)
                result=bytearray()
                while True:
                    header=exact(4)
                    size=struct.unpack("!i",header)[0]
                    if size in ($UNVERIFIED,-1,0):
                        if conn is not None:
                            try: conn.sendall(header)
                            except OSError: pass
                        elif size:
                            raise OSError(errno.ENOENT if size==-1 else errno.EIO,"read rejected")
                        return bytes(result)
                    if not 0<size<=$BODY: raise ValueError()
                    crc=struct.unpack("!I",exact(4))[0]
                    data=exact(size)
                    if zlib.crc32(data)!=crc: raise ValueError()
                    if conn is None:
                        result.extend(data)
                        if len(result)>(count if count is not None else $MAX_FILE): raise ValueError()
                    else:
                        try: conn.sendall(header+data)
                        except OSError:
                            print("OEF6:SKIP")
                            continue
                    print("OEF6:ACK")
            def stop(*args): raise SystemExit(0)
            signal.signal(signal.SIGHUP,stop)
            signal.signal(signal.SIGTERM,stop)
            os.umask(0o077)
            root=tempfile.mkdtemp(prefix="oe-",dir="/tmp")
            volume=None
            server=socket.socket(socket.AF_UNIX)
            try:
                path=root+"/phone"
                with open(path,"x") as f: f.write(client)
                os.chmod(path,0o700)
                server.bind(root+"/pipe")
                server.listen(2)
                if "PhoneMount" in globals() and hasattr(signal,"pthread_sigmask") and os.path.exists("/dev/fuse"):
                    # Do not lose the mount handle to a hangup between mount(2)
                    # returning and assignment. Initialization has a two-second limit.
                    mask=signal.pthread_sigmask(signal.SIG_BLOCK,{signal.SIGHUP,signal.SIGTERM})
                    try: volume=PhoneMount(root,download,create if can_create else None)
                    except (OSError,ImportError,AttributeError): pass
                    finally: signal.pthread_sigmask(signal.SIG_SETMASK,mask)
                print("OEF6:"+path+(" mounted" if volume else ""))
                while True:
                    ready=select.select([0,server]+([volume.fd] if volume else []),[],[])[0]
                    if 0 in ready: break
                    if volume and volume.fd in ready:
                        if volume.step()==volume.DESTROY: break
                    if server not in ready: continue
                    with server.accept()[0] as conn:
                        conn.settimeout(15)
                        try:
                            with conn.makefile("rb") as request:
                                command,n,size=struct.unpack("!3sHI",request.read(9))
                                command=command.rstrip(b"\0")
                                if command not in (b"ls",b"cat",b"put") or n>1440 or size>$MAX_FILE: continue
                                arg=request.read(n)
                                data=request.read(size)
                                if len(arg)!=n or len(data)!=size: continue
                                arg.decode("utf-8")
                        except (OSError,ValueError,struct.error): continue
                        if command==b"put":
                            status=upload(conn,arg,data)
                            try: conn.sendall(struct.pack("!i",status))
                            except OSError: pass
                            continue
                        download(command.decode(),arg,conn=conn)
            finally:
                signal.signal(signal.SIGHUP,signal.SIG_IGN)
                signal.signal(signal.SIGTERM,signal.SIG_IGN)
                if volume: volume.close()
                server.close()
                for item in ("pipe","phone"):
                    try: os.unlink(root+"/"+item)
                    except OSError: pass
                try: os.rmdir(root)
                except OSError: pass
        """.trimIndent()
    }
}
