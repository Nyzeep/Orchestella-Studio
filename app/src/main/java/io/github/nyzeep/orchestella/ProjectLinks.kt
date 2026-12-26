package io.github.nyzeep.orchestella

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

internal data class ProjectLink(
    val uri: Uri, val name: String, val digest: String,
    val allowWrite: Boolean = false,
    val base: Map<String, String>? = null,
) {
    fun revision(files: ProjectFiles) = copy(digest = ProjectRules.digest(files), base = ProjectDiff.index(files))
}

internal data class PendingWrite(val link: ProjectLink, val backup: String, val expected: String, val staged: String? = null)

/** Picker requests carry revisions, never a stale project-sized byte array. */
internal data class ProjectExport(
    val name: String,
    val destination: String,
    val linuxDigest: String,
    val recovery: PendingWrite? = null,
    val link: ProjectLink? = null,
    val phoneDigest: String? = null,
    val combine: Boolean = false,
)

/** Keep recovery metadata, never file contents. Do not revoke another instance's shared grant. */
internal class ProjectLinks(context: Context) {
    private val prefs = context.getSharedPreferences("project_directories_v1", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    private fun encode(link: ProjectLink) = JSONObject().put("uri", link.uri.toString()).put("name", link.name)
        .put("digest", link.digest).put("allowWrite", link.allowWrite).apply {
            link.base?.let { put("base", JSONObject(it)) }
        }

    private fun decode(value: String?): ProjectLink? = try {
        if (value == null) null else {
            val item = JSONObject(value)
            val name = item.getString("name")
            ProjectRules.checkRoot(name)
            val base = item.optJSONObject("base")?.let { obj ->
                obj.keys().asSequence().associateWith { obj.getString(it) }
            }
            ProjectLink(Uri.parse(item.getString("uri")), name, item.getString("digest"),
                item.optBoolean("allowWrite", false), base)
        }
    } catch (_: Exception) { null }

    fun get(target: ProjectTarget) = decode(prefs.getString("link." + target.bindingKey, null))
    fun last(target: ProjectTarget) = prefs.getString("last." + target.bindingKey, null)

    fun pending(target: ProjectTarget): PendingWrite? {
        val raw = prefs.getString("pending." + target.bindingKey, null) ?: return null
        val item = JSONObject(raw)
        return PendingWrite(
            decode(raw) ?: throw ProjectProblem("恢复记录损坏，请检查 Linux 工作目录。"),
            item.getString("backup"), item.getString("expected"), item.optString("staged").ifEmpty { null },
        )
    }

    fun recoveryFiles(target: ProjectTarget, record: PendingWrite, name: String): ProjectFiles {
        val digest = when (name) {
            record.backup -> record.link.digest
            record.staged -> record.expected
            else -> throw ProjectProblem("不属于本次恢复记录。")
        }
        if (!target.current() || pending(target) != record) throw ProjectProblem("恢复记录已变化，请重新打开。")
        val files = target.snapshot(name)
        if (!target.current() || pending(target) != record || ProjectRules.digest(files) != digest) {
            throw ProjectProblem("恢复副本已变化，已停止另存。请检查 Linux 目录。")
        }
        return files
    }

    fun checkAccess(target: ProjectTarget, link: ProjectLink, write: Boolean = false) {
        if (!target.current() || get(target) != link) throw ProjectProblem("会话或关联已变化，请重新打开。")
        val grant = resolver.persistedUriPermissions.firstOrNull { it.uri == link.uri }
        if (grant?.isReadPermission != true) throw PhoneDocuments.AccessDenied()
        if (write && (!link.allowWrite || !grant.isWritePermission)) {
            throw ProjectProblem("此实例没有写回权限。可另存到新目录，或重新关联并允许写回。")
        }
    }

    fun exportFiles(target: ProjectTarget, plan: ProjectExport, readPhone: (Uri) -> ProjectFiles): ProjectFiles {
        if (!target.current()) throw ProjectProblem("会话已切换，请重新选择。")
        val linux = plan.recovery?.let { recoveryFiles(target, it, plan.name) } ?: target.snapshot(plan.name)
        if (ProjectRules.digest(linux) != plan.linuxDigest || !target.current()) {
            throw ProjectProblem("选择期间 Linux 副本已变化，请重新比较或另存。")
        }
        val link = plan.link ?: return linux
        checkAccess(target, link)
        val phone = readPhone(link.uri)
        checkAccess(target, link)
        if (ProjectRules.digest(phone) != plan.phoneDigest) throw ProjectProblem("手机原件已变化，请重新比较。")
        if (!plan.combine) return linux
        return ProjectDiff.compare("", "", link.digest, phone, linux, link.base).combined
            ?: throw ProjectProblem("无法安全合并，请分别另存两份。")
    }

    fun inspect(target: ProjectTarget, record: PendingWrite, phone: AndroidProjectTree): String {
        checkAccess(target, record.link)
        val now = phone.progressIndex()
        checkAccess(target, record.link)
        val original = recoveryFiles(target, record, record.backup)
        val digest = MessageDigest.getInstance("SHA-256")
        fun index(files: ProjectFiles) = files.mapValues { (_, bytes) ->
            if (bytes == null) emptyList() else digest.digest(bytes).toList()
        }
        val before = index(original)
        if (now == before) return "手机内容与写回前一致。可另存待写版本。"
        val staged = record.staged ?: return "手机内容与写回前不同。请另存写回前备份。"
        val desired = recoveryFiles(target, record, staged)
        val changed = ProjectRules.changes(original, desired)
        val after = index(desired)
        if (now == after) return "手机内容与待写版本一致。请核对后再清除提醒。"
        val written = changed.count { now[it] == after[it] }
        val unknown = (now.keys + after.keys).filter { now[it] != after[it] && now[it] != before[it] }
        return buildString {
            append("可能只写入了部分文件。应变更 ${changed.size} 项，已有 $written 项与待写版本一致。")
            if (unknown.isNotEmpty()) append("\n缺失、未写完或另有修改（${unknown.size} 项）\n" + unknown.take(6).joinToString("\n"))
            append("\n请先另存恢复副本，再核对手机文件。")
        }
    }

    fun acknowledge(target: ProjectTarget, record: PendingWrite) = synchronized(lock) {
        if (!target.current() || pending(target) != record ||
            !prefs.edit().remove("pending." + target.bindingKey).commit()) throw IOException()
    }

    /** Store the verified backup before the first provider write. Keep it on
     * cancellation, re-entry, permission loss or a concurrent Linux edit. */
    fun writeBack(target: ProjectTarget, link: ProjectLink, backup: String, old: ProjectFiles,
                  files: ProjectFiles, phone: AndroidProjectTree): PendingWrite {
        val expected = ProjectRules.digest(files)
        val staged = "save-" + backup.removePrefix("backup-")
        val record = PendingWrite(link, backup, expected, staged)
        fun verify() {
            checkAccess(target, link, write = true)
            if (Thread.currentThread().isInterrupted ||
                ProjectRules.digest(target.snapshot(link.name)) != expected) {
                throw ProjectProblem("Linux 项目或会话已变化，请重新比较。")
            }
        }
        verify()
        if (pending(target) != null) throw ProjectProblem("请先核对上次写回的备份。")
        if (ProjectRules.digest(old) != link.digest) throw ProjectProblem("预览已变化，请重新比较。")
        ProjectRules.changes(old, files)
        target.publish(backup, old)
        if (ProjectRules.digest(target.snapshot(backup)) != link.digest) throw ProjectProblem("备份校验失败，未写回。")
        target.publish(staged, files)
        if (ProjectRules.digest(target.snapshot(staged)) != expected) throw ProjectProblem("待写副本校验失败，未写回。")
        val data = encode(link).put("backup", backup).put("expected", expected).put("staged", staged).toString()
        phone.update(link.digest, files, beforeFile = { checkAccess(target, link, write = true) }) {
            if (ProjectRules.digest(target.snapshot(backup)) != link.digest ||
                ProjectRules.digest(target.snapshot(staged)) != expected) {
                throw ProjectProblem("恢复副本已变化，未写回。请重新比较。")
            }
            verify()
            synchronized(lock) {
                if (pending(target) != null || !target.current() || get(target) != link ||
                    !prefs.edit().putString("pending." + target.bindingKey, data).commit()) throw IOException()
            }
        }
        verify()
        synchronized(lock) {
            if (!target.current() || pending(target) != record || get(target) != link) throw IOException()
            if (!prefs.edit().putString("link." + target.bindingKey, encode(link.revision(files)).toString())
                    .remove("pending." + target.bindingKey).commit()) throw IOException()
        }
        return record
    }

    fun remember(target: ProjectTarget, name: String) = synchronized(lock) {
        if (!target.current()) throw IOException()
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

    fun writable(link: ProjectLink) = link.allowWrite &&
        resolver.persistedUriPermissions.any { it.uri == link.uri && it.isReadPermission && it.isWritePermission }

    fun deleted(instanceId: String) = synchronized(lock) {
        val link = decode(prefs.getString("link." + instanceId, null))
        prefs.edit().remove("link." + instanceId).remove("last." + instanceId)
            .remove("notes." + instanceId).remove("pending." + instanceId).apply()
        if (link != null) releaseUnused(link.uri)
    }

    fun set(target: ProjectTarget, value: ProjectLink?, expected: ProjectLink? = get(target)) = synchronized(lock) {
        if (!target.current()) throw IOException()
        val old = get(target)
        if (old == null && value == null) return@synchronized
        if (old != expected) throw ProjectProblem("当前关联已变化。")
        val data = value?.let { encode(it).toString() }
        val editor = prefs.edit().putString("link." + target.bindingKey, data)
        if (value != null) editor.putString("last." + target.bindingKey, value.name)
        else if (old != null && last(target) == old.name) editor.remove("last." + target.bindingKey)
        if (!editor.commit()) throw IOException()
        if (old != null) releaseUnused(old.uri)
    }

    fun withGrant(uri: Uri, flags: Int, operation: () -> Unit) {
        val modes = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        synchronized(lock) {
            if (modes and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) throw PhoneDocuments.AccessDenied()
            val previous = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
            val existing = (if (previous?.isReadPermission == true) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (previous?.isWritePermission == true) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            resolver.takePersistableUriPermission(uri, modes)
            val owned = prefs.getInt("owned.$uri", 0) or (modes and existing.inv())
            if (owned != 0) prefs.edit().putInt("owned.$uri", owned).apply()
            inFlight[uri] = (inFlight[uri] ?: 0) + 1
        }
        try {
            if (resolver.persistedUriPermissions.none {
                it.uri == uri && it.isReadPermission &&
                    (modes and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0 || it.isWritePermission)
            }) throw PhoneDocuments.AccessDenied()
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
        if (modes == 0 || inFlight.containsKey(uri)) return
        val users = prefs.all.mapNotNull { (key, data) ->
            if (key.startsWith("link.")) decode(data as? String)?.takeIf { it.uri == uri } else null
        }
        val release = when {
            users.isEmpty() -> modes
            users.none { it.allowWrite } -> modes and Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            else -> 0
        }
        if (release == 0) return
        try {
            resolver.releasePersistableUriPermission(uri, release)
        } catch (_: SecurityException) {
            // A provider can revoke the grant before the user unlinks it.
        }
        val remaining = modes and release.inv()
        if (remaining == 0) prefs.edit().remove("owned.$uri").apply()
        else prefs.edit().putInt("owned.$uri", remaining).apply()
    }

    private companion object {
        val lock = Any()
        val inFlight = mutableMapOf<Uri, Int>()
    }
}
