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
    private val python = ProjectTemplate(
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
            "README.md" to "# 本地网页\n\n在项目目录运行 `sh run.sh`。另开实例终端进入本项目，运行 `python3 -I check.py` 验证 HTTP 200。用 Ctrl+C 停止。不要在 public 中放私密文件或软链接。\n",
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

    fun available(lite: Boolean): List<ProjectTemplate> = if (lite) listOf(lua, stats) else listOf(python, stats, docker)
}
