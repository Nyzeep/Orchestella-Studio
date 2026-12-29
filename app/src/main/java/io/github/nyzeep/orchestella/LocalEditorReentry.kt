package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.services.EndpointPolicy
import java.net.URI
import java.net.URLEncoder

internal object LocalEditorReentry {
    fun select(
        currentId: String?,
        selectedId: String?,
        closed: Boolean,
        retire: () -> Unit,
        recreate: () -> Unit,
        finish: () -> Unit,
        currentToken: String? = null,
        selectedToken: String? = null,
    ) {
        if (selectedId.isNullOrBlank()) {
            retire()
            finish()
        } else if (closed || selectedId != currentId || selectedToken != currentToken) {
            retire()
            recreate()
        }
    }
}

/** EndpointPolicy checks origin and syntax. This scope also pins the login return target. */
internal class EditorDestination(val project: ProjectIdentity?) {
    init {
        if (project != null) {
            ProjectRules.checkRoot(project.name)
            if (project.root != ProjectRoots.PRIVATE || !project.token.matches(Regex("[a-f0-9]{64}")))
                throw ProjectProblem("请在当前普通账号的项目目录重新选择。")
        }
    }

    private val expected = project?.let { "folder=" + it.path } ?: "ew=true"
    private val encoded = project?.let { "folder=" + URLEncoder.encode(it.path, "UTF-8") } ?: "ew=true"

    fun address(endpoint: EndpointPolicy, path: String): String {
        val uri = endpoint.requireAllowedEditorNavigation(endpoint.origin().resolve("$path?$encoded").toString())
        require(matches(uri))
        return uri.toASCIIString()
    }

    fun allows(endpoint: EndpointPolicy, address: String, resource: Boolean): Boolean = try {
        val uri = when {
            address.endsWith("&to=") -> endpoint.requireAllowedEditorLogin(address, project?.path)
            resource -> endpoint.requireAllowedEditorResource(address)
            else -> endpoint.requireAllowedEditorNavigation(address)
        }
        matches(uri, resource)
    } catch (_: IllegalArgumentException) {
        false
    }

    fun matches(uri: URI, resource: Boolean = false): Boolean {
        if (uri.rawQuery?.endsWith("&to=") == true) {
            // The server emits literal path separators. A WebView may retain the encoded form.
            return uri.rawPath == "/login" && uri.query == "$expected&to=" &&
                (uri.rawQuery == "$encoded&to=" || uri.rawQuery == encoded.replace("%2F", "/") + "&to=")
        }
        if (uri.path !in setOf("/", "/login", "/login/", "/logout", "/logout/")) return resource
        val query = uri.query ?: return false
        return query == expected || query == "to=/&$expected" || query == "$expected&to=/"
    }
}

/** Stage observations contain only monotonic times. No URLs, cookies or editor text. */
internal class EditorLogout(val startedAt: Long) {
    @Volatile var requestedAt = -1L
        private set
    @Volatile var loadedAt = -1L
        private set
    @Volatile var confirmedAt = -1L
        private set

    fun requested(now: Long) { if (requestedAt < 0) requestedAt = now }
    fun loginLoaded(now: Long) { if (requestedAt >= 0) loadedAt = now }
    fun confirm(now: Long, active: Boolean, passwordVisible: Boolean): Boolean {
        if (!active || !passwordVisible || requestedAt < startedAt || loadedAt < requestedAt || now < loadedAt) return false
        confirmedAt = now
        return true
    }

    fun failure(active: Boolean) = when {
        !active -> "port-released"
        requestedAt < 0 -> "not-sent"
        loadedAt < 0 -> "response-unconfirmed"
        else -> "form-unconfirmed"
    }
}
