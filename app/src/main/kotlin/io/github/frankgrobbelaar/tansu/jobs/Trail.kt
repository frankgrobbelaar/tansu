package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.FileSystem
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.areBehindLink
import io.github.frankgrobbelaar.tansu.files.parentOf

/**
 * Where a walk is: in the folders with these [ids], from the drawer's top down, [depth] folders
 * below the pick. A folder that's one of them is a link back up, as Samba shows a link to a folder:
 * as the folder itself, with the folder's own id. Gone into, it would be walked round for ever.
 * Only where [linksLookLikeFolders] can that be: elsewhere a link shows as one, and isn't gone
 * into.
 */
internal class Trail(
    private val ids: Set<String>,
    private val linksLookLikeFolders: Boolean,
    /** Whether the folder it starts in may be a link to one beside it, which isn't to be lost. */
    val fromTwin: Boolean = false,
    private val depth: Int = 0,
) {
    /** The trail in [folder], one of the folders where this trail is. */
    fun into(folder: Entry) =
        Trail(ids + listOfNotNull(folder.id), linksLookLikeFolders, depth = depth + 1)

    /**
     * Whether [entry], where this trail is, leads back up: it has the id of a folder on the trail,
     * or, where links look like folders, has none and is further down than real folders go, as a
     * link round and round on a server that gives no ids would be.
     */
    fun loopsAt(entry: Entry): Boolean {
        if (!entry.isFolder) return false
        val id = entry.id ?: return linksLookLikeFolders && depth >= JobRun.DEEPEST
        return id in ids
    }

    /**
     * Why a copy leaves out [entry], where this trail is; null if it doesn't. A link would lead it
     * somewhere else entirely, maybe back up the tree. One that's [moving] what's there leaves a
     * folder that may be a link to one beside it as well: all that's in it would go with whichever
     * of the two comes first, and leave the other empty.
     */
    fun leaves(entry: Entry, moving: Boolean): Failure.Reason? =
        when {
            entry.isLink || loopsAt(entry) -> Failure.Reason.Link
            entry.hasTwin && moving -> Failure.Reason.Twin
            else -> null
        }
}

/**
 * Where the walks into the [job]'s picks in [files] start, asked again with [patience]. What the
 * picks are in is looked at once for all of them.
 */
internal class Trailheads(
    private val files: FileSystem,
    private val job: Job,
    private val patience: Patience,
) {
    private val idsAbove = mutableMapOf<String, Set<String>>()
    private val beside = mutableMapOf<String, List<Entry>>()

    /**
     * The trail in [pick]: its id, and those of the folders it's in up to the drawer's top, so a
     * link back up to any of them isn't gone into. Only a drawer that gives folders ids is asked.
     * Fails if one of those folders can't be looked at: walked without that folder's id, a link
     * back up to it would take everything in it along.
     *
     * If the pick goes, what's beside it is looked at too, for one it may be a link to.
     */
    suspend fun trailIn(pick: Entry): Trail {
        val looks = files.linksLookLikeFolders
        val id = pick.id ?: return Trail(emptySet(), looks)
        val folder = parentOf(pick.path)
        val ids = idsAbove.getOrPut(folder) { idsUpFrom(folder) }
        val goes = job.kind != Job.Kind.Copy
        return Trail(ids + id, looks, fromTwin = looks && goes && hasTwin(pick, folder))
    }

    private suspend fun idsUpFrom(folder: String): Set<String> =
        generateSequence(folder) { if (it == "/") null else parentOf(it) }
            .toList()
            .mapNotNull { path -> patience.retrying({ null }) { files.stat(path) }?.id }
            .toSet()

    /**
     * Whether another in [folder] is the very one [pick] is. One picked along with it doesn't count
     * for a delete, as both go. A move would have all that's in it go with whichever comes first.
     */
    private suspend fun hasTwin(pick: Entry, folder: String): Boolean {
        val there =
            beside.getOrPut(folder) {
                patience.retrying({ null }) { files.list(folder) }.filter { it.hasTwin }
            }
        val itself = there.find { it.path == pick.path } ?: return false
        val goAlong =
            if (job.kind == Job.Kind.Delete) job.picks.map { it.path } else listOf(pick.path)
        return there.any { it.id == itself.id && it.path !in goAlong }
    }
}

/**
 * Everything in [folder], files before the folders that hold them, by [list]. A link goes on its
 * own, and isn't gone into: that would empty the folder it leads to. So does one that shows itself
 * only now: a folder the [trail] in [folder] loops at, one that says so from the inside, or one
 * that may be a link to another beside it. A folder gone already counts, with all it held; one that
 * can't be listed has [failed].
 */
internal suspend fun inside(
    folder: Entry,
    trail: Trail,
    list: suspend (String) -> List<Entry>,
    failed: (Entry, Failure.Reason) -> Unit,
): List<Entry> {
    if (trail.fromTwin) return listOf(folder.copy(isLink = true, hasTwin = true))
    val children =
        try {
            list(folder.path)
        } catch (_: FileSystemException.NotFound) {
            return listOf(folder)
        } catch (e: FileSystemException) {
            failed(folder, reasonOf(e))
            return emptyList()
        }
    if (children.areBehindLink) return listOf(folder.copy(isLink = true))
    val all = mutableListOf<Entry>()
    for (child in children) {
        when {
            !child.isOwnFolder -> all += child
            trail.loopsAt(child) -> all += child.copy(isLink = true)
            else -> all += inside(child, trail.into(child), list, failed)
        }
    }
    return all + folder
}
