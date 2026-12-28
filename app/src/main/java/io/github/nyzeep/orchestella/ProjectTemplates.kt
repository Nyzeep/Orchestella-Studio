package io.github.nyzeep.orchestella

/** Offline starter projects. Creating files never starts a process or installs dependencies. */
internal data class ProjectTemplate(
    val name: String, val title: String, val help: String, val files: ProjectFiles,
)

internal object ProjectTemplates {
    private fun source(vararg pairs: Pair<String, String?>): ProjectFiles =
        pairs.associate { (name, text) -> name to text?.toByteArray() }

    private val stats = ProjectTemplate(
        "text-lab", "文本统计 · Shell", "统计示例文件字节数，写入 result.txt。无需联网。",
        source(
            "data" to null, "data/input.txt" to "Linux\nAndroid\nOrchestella\n",
            "run.sh" to "wc -c < data/input.txt > result.txt\ncat result.txt\n",
            "README.md" to "# 文本统计\n\n在项目目录运行 `sh run.sh`。把 data/input.txt 替换成自己的数据后可重复运行。\n",
        ),
    )
    private val lua = ProjectTemplate(
        "lua-lab", "Lua · 文本转换", "用内置 Lua 把输入转换为大写并保存。无需下载。",
        source(
            "src" to null, "data" to null, "data/input.txt" to "Hello, Orchestella!",
            "src/main.lua" to "print(input():upper())\n",
            "run.sh" to "lua src/main.lua < data/input.txt > result.txt\ncat result.txt\n",
            "README.md" to "# 轻量 Linux · Lua\n\n用 `edit src/main.lua` 编辑，运行 `sh run.sh`，在 result.txt 查看输出。\n",
        ),
    )
    val web = ProjectTemplate(
        "web-lab", "本地网页 · Python", "用 Python 3 预览静态网页。仅监听实例内的 127.0.0.1:8000，按 Ctrl+C 停止。",
        source(
            "public" to null,
            "public/index.html" to """<!doctype html>
                |<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width">
                |<title>我的 Linux 工作站</title>
                |<style>body{font:18px/1.7 system-ui;margin:10vw auto;padding:1.5rem;max-width:38rem;background:#11231f;color:#edf8f0}code{color:#93efc6}</style>
                |<p>Orchestella Studio</p><h1>第一个本地页面</h1>
                |<p>修改 <code>public/index.html</code>，刷新查看变化。</p></html>
                |""".trimMargin(),
            "run.sh" to "set -eu\nexec python3 -I -m http.server 8000 --bind 127.0.0.1 --directory public\n",
            "check.py" to "from urllib.request import urlopen\nwith urlopen('http://127.0.0.1:8000/', timeout=3) as response:\n    print(response.status, len(response.read()))\n",
            "README.md" to "# 本地网页\n\n编辑 public/index.html。支持手机预览的实例可在「项目目录」打开本项目，确认 Python 3 后预览静态页面。预览不执行项目脚本，只显示启动时的 HTML 和内联样式。\n\n也可以先检查 run.sh，在终端手动运行 `sh run.sh`，按 Ctrl+C 停止。不要在 public 中放私密文件或软链接。\n",
        ),
    )
    val notes = ProjectTemplate(
        "notes-api", "便签 API · Python + SQLite", "离线创建可持久保存的 JSON 服务。需要包含 sqlite3 的 Python 3，默认仅监听实例回环端口 8001。",
        source(
            "server.py" to """"Local demo with a bounded SQLite notebook and no external dependencies."
                |import json
                |import sqlite3
                |import sys
                |from http.server import BaseHTTPRequestHandler, HTTPServer
                |
                |PORT = int(sys.argv[1]) if len(sys.argv) == 2 else 8001
                |if not 1024 <= PORT <= 65535:
                |    raise SystemExit("Choose a port from 1024 to 65535")
                |
                |
                |class Api(BaseHTTPRequestHandler):
                |    def setup(self):
                |        self.request.settimeout(5)
                |        super().setup()
                |
                |    def trusted(self):
                |        return (self.headers.get("Host") == f"127.0.0.1:{PORT}"
                |                and "Origin" not in self.headers and "Transfer-Encoding" not in self.headers)
                |
                |    def reply(self, status, obj):
                |        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
                |        self.send_response(status)
                |        self.send_header("Content-Type", "application/json; charset=utf-8")
                |        self.send_header("Content-Length", str(len(data)))
                |        self.send_header("Cache-Control", "no-store")
                |        self.send_header("X-Content-Type-Options", "nosniff")
                |        self.end_headers()
                |        self.wfile.write(data)
                |
                |    def do_GET(self):
                |        if not self.trusted():
                |            return self.reply(403, {"error": "loopback clients only"})
                |        if self.path == "/health":
                |            db.execute("SELECT id FROM notes LIMIT 1")
                |            return self.reply(200, {"status": "ok"})
                |        if self.path != "/notes":
                |            return self.reply(404, {"error": "unknown route"})
                |        rows = db.execute("SELECT id, body FROM notes ORDER BY id DESC LIMIT 20")
                |        self.reply(200, [dict(row) for row in rows])
                |
                |    def do_POST(self):
                |        if not self.trusted():
                |            return self.reply(403, {"error": "loopback clients only"})
                |        if self.path != "/notes":
                |            return self.reply(404, {"error": "unknown route"})
                |        if self.headers.get_content_type() != "application/json":
                |            return self.reply(415, {"error": "send JSON"})
                |        try:
                |            length = int(self.headers.get("Content-Length", "0"))
                |            if not 1 <= length <= 4096:
                |                return self.reply(413, {"error": "expected 1-4096 bytes"})
                |            data = self.rfile.read(length)
                |            if len(data) != length:
                |                raise ValueError()
                |            body = json.loads(data)["body"]
                |            if not isinstance(body, str) or not body.strip() or len(body.encode()) > 1024:
                |                raise ValueError()
                |        except (ValueError, TypeError, KeyError, RecursionError):
                |            return self.reply(400, {"error": "send a nonempty body up to 1024 UTF-8 bytes"})
                |        with db:
                |            if db.execute("SELECT count(*) FROM notes").fetchone()[0] >= 1000:
                |                return self.reply(409, {"error": "demo limit reached"})
                |            saved = db.execute("INSERT INTO notes(body) VALUES (?)", (body,)).lastrowid
                |        self.reply(201, {"id": saved})
                |
                |
                |with HTTPServer(("127.0.0.1", PORT), Api) as server:
                |    db = sqlite3.connect("notes.sqlite3")
                |    db.row_factory = sqlite3.Row
                |    db.execute("CREATE TABLE IF NOT EXISTS notes(id INTEGER PRIMARY KEY, body TEXT NOT NULL)")
                |    try:
                |        print(f"Ready on http://127.0.0.1:{PORT}/health  (Ctrl+C to stop)", flush=True)
                |        server.serve_forever()
                |    except KeyboardInterrupt:
                |        pass
                |    finally:
                |        db.close()
                |""".trimMargin(),
            "check.py" to """import json
                |import sys
                |from http.client import HTTPConnection
                |
                |port = int(sys.argv[1]) if len(sys.argv) > 1 else 8001
                |def request(method, path, expected, data=None):
                |    client = HTTPConnection("127.0.0.1", port, timeout=4)
                |    try:
                |        client.request(method, path, data, {"Content-Type": "application/json"})
                |        result = client.getresponse()
                |        if result.status != expected:
                |            raise SystemExit(f"{path} returned {result.status}")
                |        return json.load(result)
                |    finally:
                |        client.close()
                |
                |if request("GET", "/health", 200) != {"status": "ok"}:
                |    raise SystemExit("unexpected health response")
                |if len(sys.argv) == 3:
                |    data = json.dumps({"body": sys.argv[2]}).encode()
                |    receipt = request("POST", "/notes", 201, data)
                |rows = request("GET", "/notes", 200)
                |if len(sys.argv) == 3 and not any(r["id"] == receipt["id"] and r["body"] == sys.argv[2] for r in rows):
                |    raise SystemExit("write could not be verified")
                |print("HTTP 200 | SQLite OK | recent:", len(rows))
                |""".trimMargin(),
            "run.sh" to """set -eu
                |umask 077
                |python3 -ISB -c 'import http.server, sqlite3' 2>/dev/null || {
                |    echo '需要包含 sqlite3 的 Python 3 环境。' >&2
                |    exit 1
                |}
                |exec python3 -ISB server.py "$@"
                |""".trimMargin(),
            "README.md" to """# 便签 API
                |需要 Python 3 的 http.server 与 sqlite3。无需 pip、联网或 Docker。
                |
                |1. 在此目录执行 `sh run.sh`。默认端口为 8001，端口占用时可改为 `sh run.sh 8002`。
                |2. 在同一实例的第二个终端进入此目录，执行 `python3 -I check.py`，应看到 HTTP 200。
                |3. 执行 `python3 -I check.py 8001 hello` 添加便签并核对返回编号。使用其他端口时替换 8001。
                |4. 按 Ctrl+C 结束服务。重启后再运行检查，确认本地文件 notes.sqlite3 中的记录仍在。
                |
                |GET /health 验证数据库，GET /notes 返回最近 20 条。POST /notes 需要 application/json，示例请求体为 {"body":"hello"}。最多 1,000 条。
                |仅监听实例回环地址，供同一实例的程序演示，无用户认证。不要放入私密内容、转发到外网或在运行中复制数据库。
                |""".trimMargin(),
        ),
    )

    private val docker = ProjectTemplate(
        "docker-lab", "容器服务 · Docker", "需要 Docker Engine 和本地 Alpine 镜像。仅用实例回环端口 18081，不自动下载镜像。",
        source(
            "run.sh" to """set -eu
                |image=${'$'}{IMAGE:-alpine:latest}
                |docker image inspect "${'$'}image" >/dev/null 2>&1 || {
                |    echo '需要已缓存的 Alpine。运行 docker image ls，再用 IMAGE=本地镜像名 sh run.sh。'
                |    exit 1
                |}
                |exec docker run --pull=never -d --name oe-web-demo \
                |  --label io.orchestella.service=true --label io.orchestella.sample=web-v1 \
                |  --user 65534:65534 --security-opt no-new-privileges --cap-drop ALL --read-only \
                |  --pids-limit 32 --memory 64m -p 127.0.0.1:18081:8080 \
                |  "${'$'}image" /bin/busybox nc -ll -p 8080 -e /bin/busybox sh -ec '
                |    while IFS= read -r line; do [ "${'$'}{#line}" -gt 1 ] || break; done
                |    printf "HTTP/1.0 200 OK\r\nContent-Length: 14\r\n\r\nOrchestella OK"
                |  '
                |""".trimMargin(),
            "README.md" to "# Docker 本地服务\n\n需要 Docker Engine 和本地 Alpine 镜像。命令创建只读的 oe-web-demo 容器。运行 `curl http://127.0.0.1:18081/`，用 `sh stop.sh` 停止并移除示例。\n",
            "stop.sh" to """set -eu
                |id=${'$'}(docker inspect --format '{{.Id}}' oe-web-demo)
                |[ "${'$'}(docker inspect --format '{{index .Config.Labels "io.orchestella.sample"}}' "${'$'}id")" = web-v1 ] || exit 1
                |docker stop "${'$'}id"
                |docker rm "${'$'}id"
                |""".trimMargin(),
        ),
    )

    fun available(lite: Boolean): List<ProjectTemplate> = if (lite) listOf(lua, stats) else listOf(web, stats, notes, docker)
}
