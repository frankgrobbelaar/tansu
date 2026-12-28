package io.github.frankgrobbelaar.tansu.files

/**
 * What tells a folder on a share from any other: its [id] there or, as some versions of Samba can
 * give one folder two, when it was last [written] to and last [changed], to the tick.
 */
internal data class FolderMark(val id: Long, val written: Long, val changed: Long) {
    fun isOf(other: FolderMark) =
        id == other.id || (written == other.written && changed == other.changed)
}

/**
 * Tells the links on a share from its folders. Samba shows a link to a folder as the folder it
 * leads to, and nothing in the listing the link is in says otherwise. What it leads to does: that
 * folder's `..` is the one it's really in, not the one the link is in. Only a link to a folder
 * right beside it can't be told that way.
 *
 * What a server says of `..` counts once it has been right about one: some say nothing, or
 * something that means nothing, and tansu won't move or delete what it takes for a link.
 */
internal class SmbLinks {
    /** The folders met lately, by their paths, the longest ago first. */
    private val met = LinkedHashMap<String, FolderMark>(0, LOAD, true)

    /** Whether this server has said which folder one is in, and been right. */
    @Volatile private var tells = false

    /** The folder at [path] is [mark]. */
    @Synchronized
    fun meet(path: String, mark: FolderMark) {
        met[path] = mark
        if (met.size > MOST) met -= met.keys.first()
    }

    /**
     * Whether the folder at [path] is a link, by its listing: [own] is its `.`, and [above] its
     * `..`, each null if the server doesn't say. [ask] asks the server which folder is at a path.
     */
    fun isLink(
        path: String,
        own: FolderMark?,
        above: FolderMark?,
        ask: (String) -> FolderMark?,
    ): Boolean {
        if (own == null) return false
        meet(path, own)
        return when {
            path == "/" -> false
            // Samba doesn't say what the share itself is in, so this may be a link to its top.
            above == null -> own.id == (metAt("/") ?: askFor("/", ask))?.id
            // Some servers give a folder as its own `..`, which says nothing.
            above.id == own.id -> false
            else -> !isAt(parentOf(path), above, ask)
        }
    }

    /** Whether the folder at [path] is [mark], as far as this server can be trusted to say. */
    private fun isAt(path: String, mark: FolderMark, ask: (String) -> FolderMark?): Boolean {
        // Another may have come there since it was met.
        val there = metAt(path)?.takeIf { it.isOf(mark) } ?: askFor(path, ask)
        if (there?.id == mark.id) tells = true
        return !tells || there == null || there.isOf(mark)
    }

    @Synchronized private fun metAt(path: String): FolderMark? = met[path]

    private fun askFor(path: String, ask: (String) -> FolderMark?): FolderMark? =
        ask(path)?.also { meet(path, it) }

    private companion object {
        /** Far more than the folders above any one, which are asked for most. */
        const val MOST = 1_000
        const val LOAD = 0.75f
    }
}
