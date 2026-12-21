package io.github.nyzeep.orchestella.ssh

import java.net.URI

/** Only the editable fields cross the Flutter boundary. The store owns the rest. */
data class SshProfileDraft(
    val label: String,
    val host: String,
    val port: String,
    val username: String,
) {

    val portError: Boolean
        get() {
            val trimmed = port.trim()
            if (trimmed.isEmpty()) return false
            val value = trimmed.toIntOrNull() ?: return true
            return value !in 1..65535
        }

    /**
     * Applies the historical fallbacks: blank label/host/user fall back to the
     * page defaults, and an unparsable port falls back to 22. [base] keeps the
     * id and instance binding when editing.
     */
    fun toProfile(
        base: SshProfile?,
        instanceId: String?,
        defaultLabel: String,
    ): SshProfile {
        val resolvedLabel = label.trim().ifEmpty { defaultLabel }
        val resolvedHost = host.trim().ifEmpty { "127.0.0.1" }
        val resolvedPort = port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 22
        val resolvedUser = username.trim().ifEmpty { "root" }
        val profile = base ?: SshProfile(label = resolvedLabel, instanceId = instanceId)
        return profile.copy(
            label = resolvedLabel,
            host = resolvedHost,
            port = resolvedPort,
            username = resolvedUser,
        )
    }
}

object SshProfileDraftSpec {

    fun new(
        defaultLabel: String,
        defaultHost: String,
        defaultPort: Int,
        defaultUser: String,
    ): SshProfileDraft = SshProfileDraft(
        label = defaultLabel,
        host = defaultHost,
        port = defaultPort.toString(),
        username = defaultUser,
    )

    fun edit(profile: SshProfile): SshProfileDraft = SshProfileDraft(
        label = profile.label,
        host = profile.host,
        port = profile.port.toString(),
        username = profile.username,
    )
}

/** Only expose the saved address to a client. A profile cannot append a command,
 * a password, URI query or shell options to a copyable login. */
internal fun SshProfile.clientUri(): String? {
    if (port !in 1..65535 || !username.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*"))) return null
    if (!host.matches(Regex("[A-Za-z0-9_.:\\[\\]-]+")) || host.startsWith('-')) return null
    return runCatching { URI("ssh", username, host, port, null, null, null).toASCIIString() }.getOrNull()
}
