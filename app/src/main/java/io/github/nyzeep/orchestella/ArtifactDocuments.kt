package io.github.nyzeep.orchestella

import java.util.UUID

/** Keep opaque provider IDs separate from display names, including Unicode aliases. */
internal object ArtifactDocuments {
    const val MAX_CHILDREN = 2048

    fun proposedName(path: String): String {
        TerminalArtifactProtocol.checkPath(path)
        val leaf = path.substringAfterLast('/')
        val prefix = "oe-" + UUID.randomUUID().toString().replace("-", "") + "-"
        return if ((prefix + leaf).toByteArray().size <= ProjectRules.LEAF_BYTES) {
            prefix + leaf
        } else {
            prefix + "artifact.bin"
        }
    }

    data class Child(val id: String, val name: String, val bytes: Long?, val writable: Boolean, val removable: Boolean)

    data class Version(
        val device: Long, val inode: Long, val owner: Int, val group: Int, val mode: Int, val bytes: Long,
        val modified: Long, val changed: Long, val modifiedNanos: Long?, val changedNanos: Long?,
    ) {
        fun sameFile(other: Version): Boolean = device == other.device && inode == other.inode &&
            owner == other.owner && group == other.group && mode == other.mode

        // Second-resolution timestamps are not sufficient to authorize cleanup.
        fun ownsPrefix(other: Version): Boolean = modifiedNanos != null && changedNanos != null &&
            (modifiedNanos != 0L || changedNanos != 0L) && this == other
    }

    class Snapshot(private val parent: String, private val wanted: String, before: List<Child>) {
        private val prior = index(before)

        init {
            require(parent.isNotEmpty() && prior.values.none { alias(it.name) })
        }

        fun fresh(id: String, listed: List<Child>, direct: Child, size: Long): Child {
            require(id !in prior && id != parent && size >= 0)
            val now = index(listed)
            // Existing children can change size but cannot change identity, disappear
            // or be confused with the new name during this operation.
            require(now.size == prior.size + 1 && prior.all { (key, old) -> now[key]?.name == old.name })
            require(direct.id == id && direct.name == wanted && direct.bytes == size && direct.writable)
            require(now[id] == direct && now.values.count { alias(it.name) } == 1)
            return direct
        }

        fun removed(listed: List<Child>): Boolean {
            val now = index(listed)
            return now.size == prior.size && prior.all { (key, old) -> now[key]?.name == old.name }
        }

        private fun alias(name: String) = ProjectRules.alias(name) == ProjectRules.alias(wanted)

        private fun index(children: List<Child>): Map<String, Child> {
            require(children.size <= MAX_CHILDREN)
            val index = children.associateBy {
                require(it.id.isNotBlank() && it.id != parent && it.name.isNotBlank())
                it.id
            }
            require(index.size == children.size)
            return index
        }
    }
}
