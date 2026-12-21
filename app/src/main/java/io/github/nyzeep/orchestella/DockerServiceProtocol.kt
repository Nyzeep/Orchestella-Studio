package io.github.nyzeep.orchestella

import java.io.InputStream
import java.io.OutputStream

/** A single private PTY exchange. Only the APK's fixed Docker queries and a
 * validated full ID can reach the shell. Never return inspect JSON or logs. */
internal object DockerServiceProtocol {
    const val LIMIT = 12
    private val idPattern = Regex("[0-9a-f]{64}")
    private val namePattern = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
    private val portPattern = Regex("[1-9][0-9]{0,4}")
    private val states = setOf("created", "running", "paused", "restarting", "exited", "removing", "dead")
    private val health = setOf("none", "starting", "healthy", "unhealthy")

    data class Container(
        val id: String,
        val name: String,
        val state: String,
        val exitCode: Int,
        val health: String,
        val controllable: Boolean,
        val ports: List<Int>,
    )

    private const val PREPARE = "exec /bin/sh -c 'stty -echo || exit; " +
        "printf \"\\n%s%s\\n\" OE_DOCKER: READY; " +
        "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /bin/sh -s 2>/dev/null'\r"

    // Avoid activating a stopped daemon via its socket. Ignore user contexts,
    // proxies and CLI configuration. Never connect to a remote Docker daemon.
    private const val SETUP = """set -efu
active() {
    test -S /run/docker.sock || exit 1
    read -r pid < /run/docker.pid || test -n "${'$'}pid"
    case "${'$'}pid" in ''|*[!0-9]*) exit 1;; esac
    test "$(cat /proc/${'$'}pid/comm)" = dockerd || exit 1
}
d() { active; timeout 18 /usr/bin/docker --config /proc/self --host unix:///run/docker.sock "$@"; }
list() {
    d network ls --filter driver=bridge --format 'OE_DOCKER:N {{json .Name}}' || exit 1
    ids=$(d container ls -q --no-trunc --last ${LIMIT + 1} --filter label=io.orchestella.service=true) || exit 1
    fmt=$1
    set -- ${'$'}ids
    for id do
        case "${'$'}id" in *[!a-f0-9]*) exit 1;; esac
        test "${'$'}{#id}" = 64 || exit 1
    done
    if test "$#" -gt 0; then d container inspect --format "${'$'}fmt" "$@" || exit 1; fi
    echo OE_DOCKER:END
}
echo OE_DOCKER:SETUP
"""

    // A named volume can also bind a host directory. Admit no mounts, and
    // encode network names as JSON so they cannot create protocol records.
    private const val HEALTH = "{{with index .State \"Health\"}}{{.Status}}{{else}}none{{end}}"
    private const val FORMAT = "OE_DOCKER:C {{.Id}} {{.Name}} {{.State.Status}} {{.State.ExitCode}} $HEALTH " +
        "{{if and (eq (index .Config.Labels \"io.orchestella.service\") \"true\") " +
        "(not .HostConfig.Privileged) (not .HostConfig.AutoRemove) (not .HostConfig.PublishAllPorts) " +
        "(not .Mounts) (not .HostConfig.CapAdd) (not .HostConfig.Devices) " +
        "(not .HostConfig.DeviceRequests) (not .HostConfig.PidMode) " +
        "(not .HostConfig.UTSMode) (eq .HostConfig.IpcMode \"private\") " +
        "(eq .Config.User \"65534:65534\") .HostConfig.ReadonlyRootfs " +
        ".HostConfig.SecurityOpt (eq (len .HostConfig.SecurityOpt) 1) " +
        "(eq (index .HostConfig.SecurityOpt 0) \"no-new-privileges\" \"no-new-privileges:true\" \"no-new-privileges=true\") " +
        ".HostConfig.CapDrop (eq (len .HostConfig.CapDrop) 1) (eq (index .HostConfig.CapDrop 0) \"ALL\")}}" +
        "ok{{else}}no{{end}} " +
        "{{json .HostConfig.NetworkMode}} {{range \$n, \$_ := .NetworkSettings.Networks}}{{json \$n}},{{end}}-" +
        "{{range .HostConfig.PortBindings}}{{range .}} {{if eq .HostIp \"127.0.0.1\"}}{{.HostPort}}{{else}}external{{end}}{{end}}{{end}}"

    fun validate(action: String, id: String?) {
        require(if (action == "list") id == null else
            (action == "start" || action == "stop") && id != null && idPattern.matches(id))
    }

    // W04ServiceContinuity also drives this production protocol from Java.
    @JvmOverloads
    fun exchange(
        input: InputStream,
        output: OutputStream,
        action: String,
        id: String?,
        current: () -> Boolean,
        pause: (Long) -> Unit = Thread::sleep,
    ): List<Container> {
        validate(action, id)
        val reader = input.buffered()
        var remaining = 32 * 1024
        fun line(): String {
            val text = StringBuilder()
            while (--remaining >= 0 && text.length < 1024) {
                when (val b = reader.read()) {
                    -1 -> error("closed")
                    10 -> return text.toString()
                    13 -> Unit
                    else -> text.append(b.toChar())
                }
            }
            error("overflow")
        }
        fun send(command: String) {
            check(!Thread.currentThread().isInterrupted && current())
            output.write(command.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        fun list(): List<Container> {
            send("list '$FORMAT'\n")
            val networks = mutableSetOf<String>()
            val result = mutableListOf<Container>()
            while (true) {
                val row = line()
                when {
                    row == "OE_DOCKER:END" -> return result
                    row.startsWith("OE_DOCKER:N ") -> {
                        val name = row.substringAfter(' ')
                        if (name.startsWith('"') && name.endsWith('"') &&
                            namePattern.matches(name.removeSurrounding("\""))) networks += name
                    }
                    row.startsWith("OE_DOCKER:C ") -> {
                        check(result.size <= LIMIT)
                        val container = parse(row.split(' '), networks)
                        check(result.none { it.id == container.id })
                        result += container
                    }
                    else -> error("unexpected reply")
                }
            }
        }

        send(PREPARE)
        while (line() != "OE_DOCKER:READY") {
            // Discard bounded login chatter and command echo before stty.
        }
        send(SETUP)
        check(line() == "OE_DOCKER:SETUP")
        val before = list()
        if (action == "list") return before
        val target = before.take(LIMIT).single { it.id == id }
        check(target.controllable)
        val change = if (action == "start") {
            check(target.state == "created" || target.state == "exited")
            "start"
        } else {
            check(target.state == "running")
            "stop -t 10"
        }
        send("d container $change ${target.id} >/dev/null && echo OE_DOCKER:CHANGED || exit 1\n")
        check(line() == "OE_DOCKER:CHANGED")
        val after = list()
        val observed = after.take(LIMIT).single { it.id == id }
        check(observed.state == if (action == "start") "running" else "exited")
        if (action != "start" || observed.health != "starting" || !observed.controllable) return after

        // A successful start may precede the first health probe. Stay inside
        // the channel's interruptible deadline and inspect only this full ID.
        // A slow probe stays "starting". Never replay the state change.
        repeat(2) {
            check(current())
            pause(2_000L)
            send("d container inspect --format 'OE_DOCKER:H {{.Id}} {{.State.Status}} $HEALTH' " +
                "${observed.id} && echo OE_DOCKER:END || exit 1\n")
            val fields = line().split(' ')
            check(fields.size == 4 && fields[0] == "OE_DOCKER:H" && fields[1] == observed.id &&
                fields[2] == "running" && fields[3] in health && fields[3] != "none")
            check(line() == "OE_DOCKER:END" && current())
            if (fields[3] != "starting") {
                return after.map { if (it.id == observed.id) it.copy(health = fields[3]) else it }
            }
        }
        return after
    }

    private fun parse(fields: List<String>, networks: Set<String>): Container {
        require(fields.size >= 9 && idPattern.matches(fields[1]))
        val name = fields[2].removePrefix("/")
        require(namePattern.matches(name) && fields[3] in states && fields[5] in health)
        val exit = fields[4].toInt()
        require(exit in 0..255)
        val ports = fields.drop(9).mapNotNull {
            if (portPattern.matches(it)) it.toInt().takeIf { port -> port in 1024..65535 } else null
        }
        val mode = if (fields[7] == "\"default\"") "\"bridge\"" else fields[7]
        val allowed = fields[6] == "ok" && fields[8] == "$mode,-" && mode in networks &&
            ports.size == fields.size - 9
        return Container(fields[1], name, fields[3], exit, fields[5], allowed, ports.distinct().sorted())
    }
}
