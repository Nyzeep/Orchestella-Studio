package io.github.nyzeep.orchestella

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.io.IOException

internal data class ProjectLink(val uri: Uri, val name: String, val digest: String)

internal data class PendingWrite(val link: ProjectLink, val backup: String, val expected: String)

/** Keep recovery metadata, never file contents. Do not revoke another instance's shared grant. */
internal class ProjectLinks(context: Context) {
    private val prefs = context.getSharedPreferences("project_directories_v1", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    private fun decode(value: String?): ProjectLink? = try {
        if (value == null) null else {
            val item = JSONObject(value)
            val name = item.getString("name")
            ProjectRules.checkRoot(name)
            ProjectLink(Uri.parse(item.getString("uri")), name, item.getString("digest"))
        }
    } catch (_: Exception) { null }

    fun get(target: ProjectTarget) = decode(prefs.getString("link." + target.bindingKey, null))
    fun last(target: ProjectTarget) = prefs.getString("last." + target.bindingKey, null)

    fun pending(target: ProjectTarget): PendingWrite? {
        val raw = prefs.getString("pending." + target.bindingKey, null) ?: return null
        val item = JSONObject(raw)
        return PendingWrite(
            ProjectLink(Uri.parse(item.getString("uri")), item.getString("name"), item.getString("digest")),
            item.getString("backup"), item.getString("expected"),
        )
    }

    fun acknowledge(target: ProjectTarget, record: PendingWrite) = synchronized(lock) {
        if (!target.current() || pending(target) != record ||
            !prefs.edit().remove("pending." + target.bindingKey).commit()) throw IOException()
    }

    /** Store the verified backup before the first provider write. Keep it on
     * cancellation, re-entry, permission loss or a concurrent Linux edit. */
    fun writeBack(target: ProjectTarget, link: ProjectLink, backup: String, old: ProjectFiles,
                  files: ProjectFiles, phone: AndroidProjectTree) {
        val expected = ProjectRules.digest(files)
        val record = PendingWrite(link, backup, expected)
        fun verify() {
            if (!target.current() || Thread.currentThread().isInterrupted || get(target) != link ||
                ProjectRules.digest(target.snapshot(link.name)) != expected) {
                throw ProjectProblem("Linux 项目或会话已变化，请重新比较。")
            }
        }
        verify()
        if (pending(target) != null) throw ProjectProblem("请先核对上次写回的备份。")
        target.publish(backup, old)
        if (ProjectRules.digest(target.snapshot(backup)) != link.digest) throw ProjectProblem("备份校验失败，未写回。")
        val data = JSONObject().put("uri", link.uri.toString()).put("name", link.name)
            .put("digest", link.digest).put("backup", backup).put("expected", expected).toString()
        synchronized(lock) {
            if (pending(target) != null || !target.current() || get(target) != link ||
                !prefs.edit().putString("pending." + target.bindingKey, data).commit()) throw IOException()
        }
        phone.update(link.digest, files, ::verify)
        verify()
        synchronized(lock) {
            if (pending(target) != record || get(target) != link) throw IOException()
            set(target, link.copy(digest = expected))
            acknowledge(target, record)
        }
    }

    fun remember(target: ProjectTarget, name: String) {
        prefs.edit().putString("last." + target.bindingKey, name).apply()
    }

    // A suggestion, never launch authority. Keep it separate from ordinary file exchanges.
    fun lastNotes(target: TerminalProjectTarget): String? =
        prefs.getString("notes." + target.bindingKey, null)?.takeIf(DebianSetup::isNotesProject)

    fun rememberNotes(target: TerminalProjectTarget, name: String) {
        if (target.current() && DebianSetup.isNotesProject(name)) {
            prefs.edit().putString("notes." + target.bindingKey, name).apply()
        }
    }

    fun writable(uri: Uri) = resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }

    fun deleted(instanceId: String) = synchronized(lock) {
        val link = decode(prefs.getString("link." + instanceId, null))
        prefs.edit().remove("link." + instanceId).remove("last." + instanceId)
            .remove("notes." + instanceId).remove("pending." + instanceId).apply()
        if (link != null) releaseUnused(link.uri)
    }

    fun set(target: ProjectTarget, value: ProjectLink?) = synchronized(lock) {
        if (!target.current()) throw IOException()
        val old = get(target)
        val data = value?.let { JSONObject().put("uri", it.uri.toString()).put("name", it.name)
            .put("digest", it.digest).toString() }
        val editor = prefs.edit().putString("link." + target.bindingKey, data)
        if (value != null) editor.putString("last." + target.bindingKey, value.name)
        if (!editor.commit()) throw IOException()
        if (old != null && old.uri != value?.uri) releaseUnused(old.uri)
    }

    fun withGrant(uri: Uri, flags: Int, operation: () -> Unit) {
        val modes = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        synchronized(lock) {
            if (modes and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) throw PhoneDocuments.AccessDenied()
            val previous = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
            resolver.takePersistableUriPermission(uri, modes)
            val existing = (if (previous?.isReadPermission == true) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (previous?.isWritePermission == true) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            val owned = prefs.getInt("owned.$uri", 0) or (modes and existing.inv())
            if (owned != 0) prefs.edit().putInt("owned.$uri", owned).apply()
            inFlight[uri] = (inFlight[uri] ?: 0) + 1
        }
        try {
            operation()
        } finally {
            synchronized(lock) {
                val remaining = inFlight.getValue(uri) - 1
                if (remaining > 0) inFlight[uri] = remaining else inFlight.remove(uri)
                releaseUnused(uri)
            }
        }
    }

    private fun releaseUnused(uri: Uri) {
        val modes = prefs.getInt("owned.$uri", 0)
        if (modes == 0 || inFlight.containsKey(uri) || prefs.all.any { (key, data) ->
                key.startsWith("link.") && decode(data as? String)?.uri == uri
            }) return
        try {
            resolver.releasePersistableUriPermission(uri, modes)
        } catch (_: SecurityException) {
            // A provider can revoke the grant before the user unlinks it.
        }
        prefs.edit().remove("owned.$uri").apply()
    }

    private companion object {
        val lock = Any()
        val inFlight = mutableMapOf<Uri, Int>()
    }
}
