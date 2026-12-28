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
 * What a folder on a share lists: itself, as its `.`, and the one it's in, as its `..`, each null
 * if the server doesn't say; the [names] of all that's in it, and which of them are [folders].
 */
internal class FolderListing(
    val own: FolderMark?,
    val above: FolderMark?,
    val names: List<String>,
    val folders: List<String>,
)

/** Asks a server about the folders on a share. Each answer is null if it won't say. */
internal interface FolderLookup {
    /** Which folder is at [path]. */
    fun at(path: String): FolderMark?

    /** What the folder at [path] lists. */
    fun listed(path: String): FolderListing?
}

/**
 * Tells the links on a share from its folders. Samba shows a link to a folder as the folder it
 * leads to, and nothing in the listing the link is in says otherwise. What it leads to does: that
 * folder's `..` is the one it's really in, not the one the link is in. Only a link to a folder
 * right beside it can't be told that way: the two are the same folder twice in one listing.
 *
 * What a server says of `..` counts once it has been right about one: some say nothing, or
 * something that means nothing, and tansu won't move or delete what it takes for a link.
 */
internal class SmbLinks {
    /** The folders met lately, by their paths, the longest ago first. */
    private val met = LinkedHashMap<String, FolderMark>(0, LOAD, true)

    /** Whether this server is right about which folder one is in; null until that's known. */
    @Volatile private var tells: Boolean? = null

    /** The folder at [path] is [mark]. */
    @Synchronized
    fun meet(path: String, mark: FolderMark) {
        met[path] = mark
        if (met.size > MOST) met -= met.keys.first()
    }

    /** Whether the folder at [path] is a link, by its [listing]. */
    fun isLink(path: String, listing: FolderListing, server: FolderLookup): Boolean {
        val own = listing.own ?: return false
        val above = listing.above
        meet(path, own)
        return when {
            path == "/" -> false
            // Samba doesn't say what the share itself is in, so this may be a link to its top.
            above == null -> own.id == (metAt("/") ?: askFor("/", server))?.id
            // Some servers give a folder as its own `..`, which says nothing.
            above.id == own.id -> false
            else -> !isAt(parentOf(path), above, server) && tells(path, listing, server)
        }
    }

    /**
     * Whether the server went through a link to what it opened at [path], which it has as [named]:
     * it's somewhere else on the share then, or under another name.
     */
    fun wentThrough(path: String, named: String, server: FolderLookup): Boolean {
        if (named.equals(path, ignoreCase = true)) return false
        // A name that means nothing on the share, as one from its disk's top does, says nothing.
        val there = server.at(parentOf(named)) ?: return false
        // What's in a folder reached through a link is no link for that.
        val inPlace = server.at(parentOf(path))?.id == there.id
        val name = nameOf(named)
        if (inPlace && name.equals(nameOf(path), ignoreCase = true)) return false
        // A name Windows wouldn't take is listed as another: then it's only the name that differs.
        return named == "/" || name in server.listed(parentOf(named))?.names.orEmpty()
    }

    /** Whether the folder at [path] is [mark], or can't be told not to be. */
    private fun isAt(path: String, mark: FolderMark, server: FolderLookup): Boolean {
        // Another may have come there since it was met.
        val there = metAt(path)?.takeIf { it.isOf(mark) } ?: askFor(path, server)
        if (there?.id == mark.id) tells = true
        return there == null || there.isOf(mark)
    }

    /**
     * Whether what this server says of `..` counts. If that hasn't come up yet, as when a job goes
     * on after Android ended tansu and what it was at is a link, it's put to the test, once: with
     * the folders that [path] is in, those in it by its [listing], and those at the share's top.
     */
    private fun tells(path: String, listing: FolderListing, server: FolderLookup): Boolean {
        tells?.let {
            return it
        }
        val around = generateSequence(parentOf(path)) { parentOf(it) }.takeWhile { it != "/" }
        val within = listing.folders.asSequence().map { join(path, it) }
        val atTop = sequence {
            yieldAll(server.listed("/")?.folders.orEmpty().map { join("/", it) })
        }
        val right =
            (around + within + atTop)
                .filter { it != path }
                .take(TRIES)
                .any { folder ->
                    val above = server.listed(folder)?.above
                    above != null && above.id == server.at(parentOf(folder))?.id
                }
        return right.also { tells = it }
    }

    @Synchronized private fun metAt(path: String): FolderMark? = met[path]

    private fun askFor(path: String, server: FolderLookup): FolderMark? =
        server.at(path)?.also { meet(path, it) }

    private companion object {
        /** Far more than the folders above any one, which are asked for most. */
        const val MOST = 1_000
        const val LOAD = 0.75f

        /** Folders to try before a server that has been right about none is taken to know none. */
        const val TRIES = 6
    }
}
