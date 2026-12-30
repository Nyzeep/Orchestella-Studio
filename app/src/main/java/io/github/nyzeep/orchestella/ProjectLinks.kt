package io.github.nyzeep.orchestella

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

internal data class ProjectLink @JvmOverloads constructor(
    val uri: Uri, val name: String, val digest: String,
    val allowWrite: Boolean = false,
    val base: Map<String, String>? = null,
    val digestVersion: Int = ProjectRules.VERSION,
    val volumeBound: Boolean = true,
    val privateRoot: Boolean = false,
    val excluded: Set<String> = emptySet(),
    val sourceName: String? = null,
) {
    val legacy get() = digestVersion == 1 || !volumeBound
    fun revision(files: ProjectFiles): ProjectLink {
        if (legacy || digestVersion != ProjectRules.VERSION) throw ProjectProblem("旧版关联只读，请重新关联。")
        ProjectPreflight.checkIncluded(files, excluded)
        return copy(digest = ProjectRules.digest(files), base = ProjectDiff.index(files))
    }
}

internal data class PendingWrite(val link: ProjectLink, val backup: String, val expected: String, val staged: String? = null)

/** Picker requests carry revisions, never a stale project-sized byte array. */
internal data class ProjectExport(
    val source: ProjectLocation,
    val name: String,
    val destination: String,
    val linuxDigest: String,
    val recovery: PendingWrite? = null,
    val link: ProjectLink? = null,
    val phoneDigest: String? = null,
    val combine: Boolean = false,
)

/** Keep recovery metadata, never file contents. Do not revoke another instance's shared grant. */
internal class ProjectLinks @JvmOverloads constructor(
    private val context: Context,
    private val volumeOf: ((String) -> String)? = null,
) {
    private val prefs = context.getSharedPreferences("project_directories_v1", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val volumes = ProjectVolumes(context)
    private val drafts = ProjectDraftStore(context)

    // SharedPreferences mutates its in-memory map even when commit returns false.
    // Restore just this instance's previous state while holding the process lock.
    private fun persist(id: String, editor: SharedPreferences.Editor) {
        val before = prefs.all
        if (runCatching { editor.commit() }.getOrDefault(false)) return
        val restored = runCatching {
            val restore = prefs.edit()
            for (prefix in listOf("link", "pending", "last", "template", "web", "notes")) {
                val key = "$prefix.$id"
                if (key !in before || before[key] is String) restore.putString(key, before[key] as String?)
            }
            restore.commit()
        }.getOrDefault(false)
        if (!restored) uncertain.getOrPut(prefs) { mutableSetOf() }.add(id)
        throw ProjectProblem("未能保存项目记录。请检查剩余空间，重启应用后核对两端和恢复副本。")
    }

    private fun uncertain(id: String) = synchronized(lock) { uncertain[prefs]?.contains(id) == true }

    private fun encode(link: ProjectLink) = JSONObject().put("uri", link.uri.toString()).put("name", link.name)
        .put("digest", link.digest).put("digestVersion", link.digestVersion).put("allowWrite", link.allowWrite).apply {
            link.base?.let { put("base", JSONObject(it)) }
            if (link.excluded.isNotEmpty()) put("excluded", org.json.JSONArray(link.excluded.sorted()))
            link.sourceName?.let { put("sourceName", it) }
        }

    private fun decode(value: String?): ProjectLink? = try {
        if (value == null) null else {
            val item = JSONObject(value)
            val version = if (item.has("digestVersion")) item.get("digestVersion") as Int else 1
            require(version == 1 || version == ProjectRules.VERSION)
            val name = item.get("name") as String
            ProjectRules.checkRoot(name)
            ProjectRules.checkVersion(listOf(name), version)
            val digest = item.get("digest") as String
            require(hash.matches(digest))
            val base = if (!item.has("base")) null else item.getJSONObject("base").let { obj ->
                require(obj.length() <= ProjectRules.COUNT)
                val values = obj.keys().asSequence().associateWith { obj.get(it) as String }
                require(values.values.all { it == "dir" || hash.matches(it) })
                ProjectRules.check(values.mapValues { if (it.value == "dir") null else byteArrayOf() })
                ProjectRules.checkVersion(values.keys, version)
                values
            }
            val uri = Uri.parse(item.get("uri") as String)
            require(uri.scheme == "content" && !uri.authority.isNullOrBlank() && android.provider.DocumentsContract.isTreeUri(uri))
            val sourceName = if (item.has("sourceName")) {
                (item.get("sourceName") as String).also { require(PhoneFolder.safeName(it)) }
            } else null
            val excluded = if (item.has("excluded")) {
                val list = item.getJSONArray("excluded")
                require(item.has("schema") && list.length() in 1..ProjectPreflight.optional.size)
                (0 until list.length()).map { list.get(it) as String }.toSet().also {
                    require(it.size == list.length() && ProjectPreflight.optional.containsAll(it))
                }
            } else emptySet()
            ProjectLink(uri, name, digest,
                if (item.has("allowWrite")) item.get("allowWrite") as Boolean else false, base, version,
                item.has("schema"), item.optString("root") == ProjectRoots.PRIVATE, excluded, sourceName)
        }
    } catch (_: Exception) { null }

    private fun volume(id: String, create: Boolean = false): String = try {
        (volumeOf?.invoke(id) ?: volumes.id(id, create)).also { require(hash.matches(it)) }
    } catch (_: Exception) {
        throw ProjectProblem("无法核对实例卷，请确认原实例和存储位置。")
    }

    fun location(target: ProjectTarget): ProjectLocation {
        if (!target.current()) throw ProjectProblem("项目会话已变化。")
        val id = target.bindingKey
        return ProjectLocation(id, ProjectRoots.checked(id, target.basePath), volume(id, create = true))
    }

    fun checkLocation(target: ProjectTarget, expected: ProjectLocation) {
        if (!target.current() || target.bindingKey != expected.instanceId || target.basePath != expected.root ||
            volume(target.bindingKey) != expected.volume) throw ProjectProblem("实例卷或项目位置已变化，请重新选择。")
    }

    private fun bind(source: ProjectLocation, item: JSONObject): String =
        item.put("schema", 1).put("instance", source.instanceId).put("volume", source.volume).put("root", source.root)
            .put("revision", java.util.UUID.randomUUID().toString()).toString()

    private fun binding(id: String, item: JSONObject): ProjectLocation? {
        if (!item.has("schema") && !item.has("instance") && !item.has("volume") &&
            !item.has("revision") && !item.has("root")) return null
        require(item.get("schema") == 1 && item.get("instance") == id)
        require(java.util.UUID.fromString(item.get("revision") as String).toString() == item.get("revision"))
        val root = if (item.has("root")) item.get("root") as String else ProjectRoots.original(id)
        val volume = (item.get("volume") as String).also { require(hash.matches(it)) }
        return ProjectLocation(id, ProjectRoots.checked(id, root), volume)
    }

    private fun storedLocation(id: String, prefix: String): ProjectLocation? =
        prefs.getString("$prefix.$id", null)?.let { binding(id, JSONObject(it)) }

    private fun checkVolume(target: ProjectTarget, prefix: String, write: Boolean = false) {
        val recorded = storedLocation(target.bindingKey, prefix)
        if (recorded == null) {
            if (write || target.basePath != ProjectRoots.original(target.bindingKey)) {
                throw ProjectProblem("旧关联未核验实例卷，请使用原目录，重新关联后再写回。")
            }
        } else checkLocation(target, recorded)
    }

    private data class Selection(val summary: ProjectSummary, val identity: ProjectIdentity? = null)

    private fun selection(id: String): Selection? {
        val saved = prefs.all
        val pending = "pending.$id" in saved
        fun invalid() = Selection(ProjectSummary(id, "", "", "legacy", "invalid", false, pending))
        if (uncertain(id)) return invalid()
        return try {
            val useTemplate = !pending && "template.$id" in saved
            val key = when {
                pending -> "pending.$id"
                useTemplate -> "template.$id"
                else -> "link.$id"
            }
            if (key !in saved) return if ("last.$id" in saved || "web.$id" in saved) invalid() else null
            val raw = saved[key] as String
            val item = JSONObject(raw)
            val recorded = binding(id, item)
            val link = if (useTemplate) null else requireNotNull(decode(raw))
            if (pending) {
                decodePending(raw)
                if ("link.$id" in saved) require(decode(saved["link.$id"] as? String) == link &&
                    storedLocation(id, "link") == recorded)
            }
            val name = item.get("name") as String
            val digest = item.get("digest") as String
            ProjectRules.checkRoot(name)
            require(hash.matches(digest))
            val entry = if (useTemplate) {
                if (item.has("preview")) (item.get("preview") as String).also { require(it in entries) } else null
            } else entries.firstOrNull { link?.base?.get(it)?.let(hash::matches) == true }
            val mode = when {
                link == null -> "template"
                link.legacy || recorded == null -> "legacy"
                link.allowWrite -> "readWrite"
                else -> "readOnly"
            }
            val state = when {
                recorded == null -> if (pending) "pending" else "invalid"
                volume(id) != recorded.volume -> "volumeChanged"
                pending -> "pending"
                link != null && resolver.persistedUriPermissions.none {
                    it.uri == link.uri && it.isReadPermission && (!link.allowWrite || it.isWritePermission)
                } -> "revoked"
                else -> "ready"
            }
            val token = if (state == "ready") projectFingerprint(id, raw) else ""
            val summary = ProjectSummary(id, name, token, mode, state, entry != null, pending)
            Selection(summary, if (state == "ready") {
                ProjectIdentity(id, requireNotNull(recorded).volume, name, digest, mode, entry, token, recorded.root)
            } else null)
        } catch (_: Exception) { invalid() }
    }

    fun recent(instanceId: String): ProjectSummary? = synchronized(lock) { selection(instanceId)?.summary }

    @JvmOverloads
    fun saveDraft(identity: ProjectIdentity, entry: String, original: ByteArray, text: String,
                  expectedRevision: String? = null): ProjectDraft =
        synchronized(lock) {
            if (resolve(identity.instanceId, identity.token) != identity || identity.previewEntry != entry) {
                throw ProjectProblem("项目或预览入口已变化，未替换原草稿。")
            }
            ProjectDraft(ProjectLocation(identity.instanceId, identity.root, identity.volumeId), identity.name,
                entry, identity.token, ProjectDraft.digest(original), text).also { drafts.save(it, expectedRevision) }
        }

    fun loadDraft(identity: ProjectIdentity): ProjectDraft? = synchronized(lock) {
        if (resolve(identity.instanceId, identity.token) != identity) throw ProjectProblem("项目已变化。")
        drafts.load(identity.instanceId)?.takeIf { it.belongsTo(identity) }
    }

    fun clearDraft(identity: ProjectIdentity, draft: ProjectDraft) = synchronized(lock) {
        if (!draft.belongsTo(identity) || resolve(identity.instanceId, identity.token) != identity) {
            throw ProjectProblem("项目已变化，已保留草稿。")
        }
        drafts.clear(draft)
    }

    // Manual rescue only. No grant, automatic replay or dependency on the current selection.
    fun rescueDraft(target: ProjectTarget): ProjectDraft? = synchronized(lock) {
        val draft = drafts.load(target.bindingKey) ?: return@synchronized null
        if (!target.current() || draft.source.volume != volume(target.bindingKey)) {
            throw ProjectProblem("请回到原实例卷查看草稿。")
        }
        draft
    }

    fun discardDraft(target: ProjectTarget, draft: ProjectDraft) = synchronized(lock) {
        if (rescueDraft(target)?.revision != draft.revision) throw ProjectProblem("草稿已变化。")
        drafts.clear(draft)
    }

    fun resolve(instanceId: String, expectedToken: String? = null): ProjectIdentity? = synchronized(lock) {
        val selected = selection(instanceId)
        if (selected == null && expectedToken == null) return@synchronized null
        val identity = selected?.identity ?: throw ProjectProblem(when (selected?.summary?.state) {
            "pending" -> "请先核对上次写回和恢复副本。"
            "revoked" -> "手机目录授权已变化，请重新关联或另存 Linux 副本。"
            "volumeChanged" -> "实例卷已变化，请回到原卷核对项目。"
            else -> "项目记录不可用，请从终端重新选择。"
        })
        if (expectedToken != null && identity.token != expectedToken) throw ProjectProblem("项目已切换，请重新打开。")
        identity
    }

    fun verify(target: ProjectTarget, expectedToken: String? = null): VerifiedProject {
        val identity = resolve(target.bindingKey, expectedToken) ?: throw ProjectProblem("尚未选择项目。")
        if (!target.current() || identity.path != "${target.basePath}/${identity.name}") throw ProjectProblem("项目会话已变化。")
        val files = target.snapshot(identity.name)
        ProjectRules.check(files)
        if (identity.previewEntry != null && files[identity.previewEntry] == null) throw ProjectProblem("预览文件已移动。")
        if (resolve(target.bindingKey, identity.token) != identity || !target.current()) throw ProjectProblem("项目会话已变化。")
        return VerifiedProject(identity, files)
    }

    fun get(target: ProjectTarget) = decode(prefs.all["link." + target.bindingKey] as? String)
    fun blocked(target: ProjectTarget): Boolean =
        uncertain(target.bindingKey) || (prefs.contains("link." + target.bindingKey) && get(target) == null) ||
            runCatching {
                storedLocation(target.bindingKey, "link")
                storedLocation(target.bindingKey, "pending")
                pending(target)
            }.isFailure

    fun last(target: ProjectTarget): String? {
        val id = target.bindingKey
        return runCatching {
            val prefix = if (prefs.contains("template.$id")) "template" else "link"
            val bound = storedLocation(id, prefix) ?: return null
            checkLocation(target, bound)
            JSONObject(requireNotNull(prefs.getString("$prefix.$id", null))).get("name") as String
        }.getOrNull()?.takeIf { runCatching { ProjectRules.checkRoot(it) }.isSuccess }
    }

    fun pending(target: ProjectTarget): PendingWrite? {
        val raw = prefs.getString("pending." + target.bindingKey, null) ?: return null
        return decodePending(raw)
    }

    private fun decodePending(raw: String): PendingWrite {
        try {
            val item = JSONObject(raw)
            val link = requireNotNull(decode(raw))
            val backup = item.get("backup") as String
            val staged = if (item.has("staged")) item.get("staged") as String else null
            val expected = item.get("expected") as String
            require(hash.matches(expected) && backup != staged && link.name != backup && link.name != staged)
            val names = listOfNotNull(backup, staged)
            names.forEach(ProjectRules::checkRoot)
            ProjectRules.checkVersion(names, link.digestVersion)
            return PendingWrite(link, backup, expected, staged)
        } catch (_: Exception) {
            throw ProjectProblem("恢复记录损坏或版本不受支持，已保留记录与副本。")
        }
    }

    fun recoveryFiles(target: ProjectTarget, record: PendingWrite, name: String): ProjectFiles {
        val digest = when (name) {
            record.backup -> record.link.digest
            record.staged -> record.expected
            else -> throw ProjectProblem("不属于本次恢复记录。")
        }
        if (!target.current() || pending(target) != record) throw ProjectProblem("恢复记录已变化，请重新打开。")
        checkVolume(target, "pending")
        val files = target.snapshot(name)
        checkVolume(target, "pending")
        if (!target.current() || pending(target) != record || !ProjectRules.matches(files, digest, record.link.digestVersion)) {
            throw ProjectProblem("恢复副本已变化，已停止另存。请检查 Linux 目录。")
        }
        return files
    }

    fun checkAccess(target: ProjectTarget, link: ProjectLink, write: Boolean = false) {
        if (blocked(target)) throw ProjectProblem("无法识别关联或恢复记录，已暂停同步。")
        if (!target.current() || get(target) != link) throw ProjectProblem("会话或关联已变化，请重新打开。")
        checkVolume(target, "link", write)
        val grant = resolver.persistedUriPermissions.firstOrNull { it.uri == link.uri }
        if (grant?.isReadPermission != true) throw PhoneDocuments.AccessDenied()
        if (write && (link.legacy || link.digestVersion != ProjectRules.VERSION || !link.allowWrite || !grant.isWritePermission)) {
            throw ProjectProblem("此实例没有写回权限。可另存到新目录，或重新关联并允许写回。")
        }
    }

    fun checkDestination(target: ProjectTarget, plan: ProjectExport, destination: Uri) {
        checkLocation(target, plan.source)
        val sources = setOfNotNull(get(target)?.uri, pending(target)?.link?.uri, plan.link?.uri, plan.recovery?.link?.uri)
        for (source in sources) ProjectDestination.check(context, source, destination)
        checkLocation(target, plan.source)
    }

    fun checkArtifactDestination(target: TerminalProjectTarget, source: ProjectLocation, destination: Uri) {
        checkLocation(target, source)
        if (blocked(target) || pending(target) != null) throw ProjectProblem("请先核对原项目关联和上次写回。")
        get(target)?.let { ProjectDestination.check(context, it.uri, destination) }
        checkLocation(target, source)
    }

    fun exportFiles(target: ProjectTarget, plan: ProjectExport, readPhone: (Uri) -> ProjectFiles): ProjectFiles {
        checkLocation(target, plan.source)
        val linux = plan.recovery?.let { recoveryFiles(target, it, plan.name) } ?: target.snapshot(plan.name)
        checkLocation(target, plan.source)
        if (ProjectRules.digest(linux) != plan.linuxDigest || !target.current()) {
            throw ProjectProblem("选择期间 Linux 副本已变化，请重新比较或另存。")
        }
        val link = plan.link ?: return linux
        checkAccess(target, link)
        ProjectRules.checkVersion(linux.keys, link.digestVersion)
        val phone = readPhone(link.uri)
        ProjectRules.checkVersion(phone.keys, link.digestVersion)
        checkAccess(target, link)
        if (ProjectRules.digest(phone) != plan.phoneDigest) throw ProjectProblem("手机原件已变化，请重新比较。")
        if (!plan.combine) return linux
        if (link.legacy) throw ProjectProblem("旧版关联只读，请分别另存。")
        return ProjectDiff.compare("", "", link.digest, phone, linux, link.base).combined
            ?: throw ProjectProblem("无法安全合并，请分别另存两份。")
    }

    fun inspect(target: ProjectTarget, record: PendingWrite, phone: AndroidProjectTree): String {
        checkAccess(target, record.link)
        phone.checkLink(record.link)
        val now = phone.progressIndex()
        ProjectRules.checkVersion(now.keys, record.link.digestVersion)
        checkAccess(target, record.link)
        val original = recoveryFiles(target, record, record.backup)
        val digest = MessageDigest.getInstance("SHA-256")
        fun index(files: ProjectFiles) = files.mapValues { (_, bytes) ->
            if (bytes == null) emptyList() else digest.digest(bytes).toList()
        }
        val before = index(original)
        val staged = record.staged ?: return if (now == before) "手机内容与写回前一致。请核对原件。"
            else "手机内容与写回前不同。请另存写回前备份。"
        val desired = recoveryFiles(target, record, staged)
        val changed = ProjectRules.changes(original, desired)
        val after = index(desired)
        if (now == before) return "手机内容与写回前一致。${changed.size} 项未见写入，可另存待写版本。"
        if (now == after) return "手机内容与待写版本一致，已核对 ${changed.size} 项。请确认后再清除提醒。"
        val written = changed.filter { now[it] == after[it] }
        val untouched = changed.filter { now[it] == before[it] }
        val unknown = (now.keys + after.keys).filter { now[it] != after[it] && now[it] != before[it] }
        return buildString {
            append("应变更 ${changed.size} 项，已有 ${written.size} 项与待写版本一致。")
            if (written.isNotEmpty()) append("\n已完成核对\n" + written.take(4).joinToString("\n"))
            if (untouched.isNotEmpty()) append("\n未见写入或仍为原版（${untouched.size} 项）\n" + untouched.take(4).joinToString("\n"))
            if (unknown.isNotEmpty()) append("\n缺失、未写完或另有修改（${unknown.size} 项）\n" + unknown.take(6).joinToString("\n"))
            append("\n不会自动补写。请先另存恢复副本，再核对手机文件。")
        }
    }

    fun acknowledge(target: ProjectTarget, record: PendingWrite) = synchronized(lock) {
        checkVolume(target, "pending")
        if (!target.current() || pending(target) != record || uncertain(target.bindingKey)) throw IOException()
        persist(target.bindingKey, prefs.edit().remove("pending." + target.bindingKey))
        releaseUnused(record.link.uri)
    }

    /** Store the verified backup before the first provider write. Keep it on
     * cancellation, re-entry, permission loss or a concurrent Linux edit. */
    fun writeBack(target: ProjectTarget, link: ProjectLink, backup: String, old: ProjectFiles,
                  files: ProjectFiles, phone: AndroidProjectTree): PendingWrite {
        ProjectPreflight.checkIncluded(files, link.excluded)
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
        phone.checkLink(link)
        if (pending(target) != null) throw ProjectProblem("请先核对上次写回的备份。")
        if (ProjectRules.digest(old) != link.digest) throw ProjectProblem("预览已变化，请重新比较。")
        ProjectRules.changes(old, files)
        target.publish(backup, old)
        if (ProjectRules.digest(target.snapshot(backup)) != link.digest) throw ProjectProblem("备份校验失败，未写回。")
        target.publish(staged, files)
        if (ProjectRules.digest(target.snapshot(staged)) != expected) throw ProjectProblem("待写副本校验失败，未写回。")
        val id = target.bindingKey
        val bound = requireNotNull(storedLocation(id, "link"))
        val data = bind(bound, encode(link).put("backup", backup).put("expected", expected).put("staged", staged))
        phone.update(link.digest, files, beforeFile = { checkAccess(target, link, write = true) }) {
            if (ProjectRules.digest(target.snapshot(backup)) != link.digest ||
                ProjectRules.digest(target.snapshot(staged)) != expected) {
                throw ProjectProblem("恢复副本已变化，未写回。请重新比较。")
            }
            verify()
            synchronized(lock) {
                if (pending(target) != null || !target.current() || get(target) != link) throw IOException()
                persist(id, prefs.edit().putString("pending.$id", data))
            }
        }
        verify()
        synchronized(lock) {
            if (!target.current() || pending(target) != record || get(target) != link) throw IOException()
            persist(id, prefs.edit().putString("link.$id", bind(bound, encode(link.revision(files))))
                    .remove("template.$id")
                    .remove("pending.$id"))
        }
        return record
    }

    fun remember(target: ProjectTarget, name: String, files: ProjectFiles) = synchronized(lock) {
        ProjectRules.checkRoot(name)
        val id = target.bindingKey
        if (!target.current() || blocked(target) || pending(target) != null) throw ProjectProblem("请先核对原项目和恢复记录。")
        val editor = prefs.edit().remove("last.$id").remove("web.$id")
        val link = get(target)
        if (link?.name == name && link.privateRoot == (target.basePath == ProjectRoots.PRIVATE)) {
            checkAccess(target, link)
            editor.remove("template.$id")
        } else {
            val item = JSONObject().put("name", name).put("digest", ProjectRules.digest(files))
                .put("preview", entries.firstOrNull { files[it] != null })
            editor.putString("template.$id", bind(location(target), item))
        }
        if (!target.current()) throw IOException()
        persist(id, editor)
    }

    // A suggestion, never launch authority. Keep it separate from ordinary file exchanges.
    fun lastNotes(target: TerminalProjectTarget): String? =
        prefs.getString("notes." + target.bindingKey, null)?.takeIf(DebianSetup::isNotesProject)

    fun rememberNotes(target: TerminalProjectTarget, name: String) {
        if (target.current() && DebianSetup.isNotesProject(name)) {
            prefs.edit().putString("notes." + target.bindingKey, name).apply()
        }
    }

    fun writable(link: ProjectLink) = !link.legacy && link.digestVersion == ProjectRules.VERSION && link.allowWrite &&
        resolver.persistedUriPermissions.any { it.uri == link.uri && it.isReadPermission && it.isWritePermission }

    fun deleted(instanceId: String) = synchronized(lock) {
        val link = decode(prefs.getString("link." + instanceId, null))
        val recovery = decode(prefs.getString("pending." + instanceId, null))
        prefs.edit().remove("link." + instanceId).remove("last." + instanceId)
            .remove("template." + instanceId)
            .remove("notes." + instanceId).remove("web." + instanceId).remove("pending." + instanceId).apply()
        if (link != null) releaseUnused(link.uri)
        if (recovery != null && recovery.uri != link?.uri) releaseUnused(recovery.uri)
        drafts.delete(instanceId)
    }

    fun set(target: ProjectTarget, value: ProjectLink?, expected: ProjectLink? = get(target)) = synchronized(lock) {
        if (!target.current()) throw IOException()
        val old = get(target)
        if (blocked(target)) {
            throw ProjectProblem("无法识别原关联记录，已保留原记录。")
        }
        if (old == null && value == null) return@synchronized
        if (old != expected) throw ProjectProblem("当前关联已变化。")
        if (pending(target) != null && (value != null || resolver.persistedUriPermissions.any {
                it.uri == old?.uri && it.isReadPermission
            })) throw ProjectProblem("请先核对上次写回，原关联和恢复副本已保留。")
        val id = target.bindingKey
        if (old != null && value?.name == old.name) checkVolume(target, "link", write = true)
        val data = value?.let { bind(location(target), encode(it)) }
        if (value != null && (value.digestVersion != ProjectRules.VERSION || decode(data) != value)) {
            throw ProjectProblem("不支持此版本的关联记录。")
        }
        val editor = prefs.edit().putString("link." + target.bindingKey, data)
        if (value != null) editor.remove("last.$id").remove("web.$id").remove("template.$id")
        else editor.remove("last.$id")
        persist(id, editor)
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
            val added = modes and existing.inv()
            val owned = prefs.getInt("owned.$uri", 0) or added
            if (owned != 0) prefs.edit().putInt("owned.$uri", owned).apply()
            val active = inFlight.getOrPut(uri) { Grant() }
            active.count++
            active.added = active.added or added
        }
        try {
            if (resolver.persistedUriPermissions.none {
                it.uri == uri && it.isReadPermission &&
                    (modes and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0 || it.isWritePermission)
            }) throw PhoneDocuments.AccessDenied()
            operation()
        } finally {
            synchronized(lock) {
                val active = inFlight.getValue(uri)
                if (--active.count == 0) {
                    inFlight.remove(uri)
                    releaseUnused(uri, active.added)
                }
            }
        }
    }

    private fun releaseUnused(uri: Uri, added: Int = 0) {
        val modes = prefs.getInt("owned.$uri", 0)
        if (modes == 0 || inFlight.containsKey(uri)) return
        var retained = 0
        for ((key, data) in prefs.all) {
            if (!key.startsWith("link.") && !key.startsWith("pending.")) continue
            val link = decode(data as? String)
            if (link == null) {
                // Unknown formats may still own pre-existing modes. Never let
                // an unreadable record keep an unrelated, newly acquired grant.
                val owner = runCatching { JSONObject(data as String).get("uri") as String }.getOrNull()
                if (owner.isNullOrBlank() || owner == uri.toString()) retained = retained or (modes and added.inv())
            } else if (link.uri == uri) {
                retained = retained or Intent.FLAG_GRANT_READ_URI_PERMISSION
                if (link.allowWrite) retained = retained or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            }
        }
        val release = modes and retained.inv()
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
        val entries = listOf("public/index.html", "index.html")
        val hash = Regex("[0-9a-f]{64}")
        val lock = Any()
        val uncertain = java.util.WeakHashMap<SharedPreferences, MutableSet<String>>()
        class Grant(var count: Int = 0, var added: Int = 0)
        val inFlight = mutableMapOf<Uri, Grant>()
    }
}
