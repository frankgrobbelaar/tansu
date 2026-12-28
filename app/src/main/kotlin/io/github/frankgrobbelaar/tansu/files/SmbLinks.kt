package io.github.frankgrobbelaar.tansu.files

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What tells a folder on a share from any other: its [id] there, and when it was last [written] to
 * and last [changed], to the tick.
 */
internal data class FolderMark(val id: Long, val written: Long, val changed: Long) {
    /** Some versions of Samba make an id out of a date, so folders made at once can share it. */
    private val idIsDate = id < 0

    /** The folder's [Entry.id]. */
    val entryId = if (idIsDate) "$id $written" else "$id"

    /** Whether it's the very folder [other] is. Some versions of Samba can give one two ids. */
    fun isOf(other: FolderMark) =
        (id == other.id && !idIsDate) || (written == other.written && changed == other.changed)

    companion object {
        /** All ones: the file id that isn't one. */
        private const val NONE = -1L

        /**
         * The mark by what a server says of a folder, or null if it gives that no [id]: 0, as Samba
         * can for a Mac, or all ones, as ReFS can.
         */
        fun of(id: Long, written: Long, changed: Long): FolderMark? =
            if (id == 0L || id == NONE) null else FolderMark(id, written, changed)
    }
}

/** What a folder on a share lists by the name [name]: the [id] it has there, 0 if it has none. */
internal class Listed(val name: String, val id: Long, val isFolder: Boolean)

/**
 * What a folder on a share lists: itself, as its `.`, and the one it's in, as its `..`, each null
 * if the server doesn't say; and all that's [inside].
 */
internal class FolderListing(
    val own: FolderMark?,
    val above: FolderMark?,
    val inside: List<Listed>,
) {
    /** The folders in it, by the path it's at. */
    fun foldersAt(path: String): Sequence<String> =
        inside.asSequence().filter { it.isFolder }.map { join(path, it.name) }
}

/** Asks a server about the folders on a share. Each answer is null if it won't say. */
internal interface FolderLookup {
    /** Which folder is at [path]. */
    fun at(path: String): FolderMark?

    /** The path the server itself has for the folder at [path]. */
    fun named(path: String): String?

    /** What the folder at [path] lists. */
    fun listed(path: String): FolderListing?
}

/**
 * Tells the links on a share from its folders. Samba shows a link to a folder as the folder it
 * leads to, and nothing in the listing the link is in says otherwise. What it leads to does: that
 * folder's `..` is the one it's really in, not the one the link is in. Only a link to a folder
 * right beside it can't be told that way: the two are the same folder twice in one listing.
 *
 * What a server says of `..` counts unless it's shown to be wrong about it: some say nothing, or
 * something that means nothing, and tansu won't move or delete what it takes for a link.
 */
internal class SmbLinks(private val time: TimeSource = TimeSource.Monotonic) {
    /** The folders met lately, by their paths, the longest ago first. */
    private val met = LinkedHashMap<String, FolderMark>(0, LOAD, true)

    /** Whether this server is right about which folder one is in; null until that's known. */
    @Volatile private var tells: Boolean? = null

    /** The folder last looked into for what the server opened there. */
    @Volatile private var looked: Looked? = null

    /** The folder at [path], which the server has as [named], and all that was [inside] it. */
    private class Looked(
        val path: String,
        val named: String,
        val inside: List<Listed>,
        val at: TimeMark,
    ) {
        /** What's listed there by just this [name]. */
        fun entry(name: String): Listed? = inside.find { it.name == name }
    }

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
            // Samba doesn't say what the share itself is in, and another may give a folder as its
            // own `..`. That says nothing, but this may be a link to the share's top.
            above == null || above == own -> own.id == (metAt("/") ?: askFor("/", server))?.id
            else -> !isAt(parentOf(path), above, server) && tells(path, listing, server)
        }
    }

    /**
     * Whether the server went through a link to what it opened at [path], which it has as [named].
     * That's in another folder then than what [path] names, or beside it. Only the server's own
     * paths can be compared: [path] may lead through a link itself, and where a name is one that
     * Windows wouldn't take, Samba lists another for it, and can't be asked for it by its own. What
     * can't be told is taken for a link.
     */
    fun wentThrough(path: String, named: String, server: FolderLookup): Boolean {
        if (named == path) return false
        val asked = nameOf(path)
        val opened = nameOf(named)
        val folder = lookInto(parentOf(path), asked, server) ?: return true
        val itself = folder.entry(asked)
        return when {
            folder.named != parentOf(named) -> true
            opened == asked -> false
            // Nothing there has just that name, so what's opened has it in other letters, small or
            // capital.
            itself == null -> !opened.equals(asked, ignoreCase = true)
            // Something else there is what was opened: by its name, or as the very same thing.
            else -> folder.inside.any { it !== itself && (it.name == opened || it.id == itself.id) }
        }
    }

    /**
     * The folder at [path], looked into for [name]: as it was a moment ago, if that was there, as
     * files with such names are deleted one after the other.
     */
    private fun lookInto(path: String, name: String, server: FolderLookup): Looked? =
        looked
            ?.takeIf { it.path == path && it.at.elapsedNow() < A_MOMENT }
            ?.takeIf { it.entry(name) != null } ?: lookInto(path, server)?.also { looked = it }

    private fun lookInto(path: String, server: FolderLookup): Looked? {
        val named = server.named(path) ?: return null
        val inside = server.listed(path)?.inside ?: return null
        return Looked(path, named, inside, time.markNow())
    }

    /** Whether the folder at [path] is [mark], or can't be told not to be. */
    private fun isAt(path: String, mark: FolderMark, server: FolderLookup): Boolean {
        // Another may have come there since it was met.
        val there = metAt(path)?.takeIf { it.isOf(mark) } ?: askFor(path, server) ?: return true
        if (there.id == mark.id) tells = true
        return there.isOf(mark)
    }

    /**
     * Whether what this server says of `..` counts. If that hasn't come up yet, as when a job goes
     * on after Android ended tansu and what it was at is a link, it's put to the test, once: with
     * the folder at [path], by its [listing], those that's in, and those at the share's top. All of
     * them may be links, as to disks elsewhere, so a server is wrong only if it's wrong about one
     * of them and about a folder in that too, and right if it's right about any.
     */
    private fun tells(path: String, listing: FolderListing, server: FolderLookup): Boolean {
        tells?.let {
            return it
        }
        val around = generateSequence(parentOf(path)) { parentOf(it) }.takeWhile { it != "/" }
        val atTop = sequence { server.listed("/")?.let { yieldAll(it.foldersAt("/")) } }
        var wrong = false
        val right =
            (sequenceOf(path) + around + atTop).distinct().take(TRIES).any { folder ->
                val listed = if (folder == path) listing else server.listed(folder)
                val said = listed?.let { isRight(folder, it, server) }
                if (said == false) wrong = true
                said == true
            }
        return (right || !wrong).also { tells = it }
    }

    /**
     * Whether the server is right about which folder the one at [path] is in, by its [listing], or
     * else about one inside it; null if there's none inside to go by.
     */
    private fun isRight(path: String, listing: FolderListing, server: FolderLookup): Boolean? {
        val own = listing.own ?: return null
        if (listing.above?.let { server.at(parentOf(path))?.isOf(it) } == true) return true
        return listing
            .foldersAt(path)
            .take(TRIES)
            .mapNotNull { server.listed(it)?.above }
            .firstOrNull()
            ?.isOf(own)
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

        /** For how long a folder looked into will do for the next file in it. */
        val A_MOMENT = 30.seconds
    }
}
