package io.github.frankgrobbelaar.tansu.files

import java.io.InputStream

/**
 * [real] as Samba shares it, with its default `follow symlinks = yes`: a link to a folder lists as
 * that folder, with the folder's own id, so nothing tells the two apart, and what's in the link is
 * what's in the folder. Samba asks whether a folder is empty, before deleting it, through a link
 * too, so a link to a folder with anything in it can't be deleted, unless it [takesLinks] away by
 * themselves, as Samba does from 4.22 on. Nor can a folder holding a link. Ids are where folders
 * really are, and tell what's behind a link to another place; [ids] false gives none, as some
 * servers do.
 */
class SambaShare(
    private val real: MemoryFileSystem,
    private val ids: Boolean = true,
    private val takesLinks: Boolean = false,
) : FileSystem by real {
    /** Each link, where it really is, to the folder it points to. */
    private val links = mutableMapOf<String, String>()

    override val linksLookLikeFolders = true

    /** Makes [path] a link to the folder [target], both where they really are. */
    fun link(path: String, target: String) = apply { links[path] = target }

    /** Every path on the share, where it really is, links among them. */
    fun paths(): Set<String> = (real.paths() + links.keys).toSortedSet()

    override suspend fun list(path: String): List<Entry> {
        val at = resolved(path)
        // Its `..` isn't the folder it was listed in.
        val behindLink =
            ids && path != "/" && (at == "/" || parentOf(at) != resolved(parentOf(path)))
        val inside = real.list(at).map { shown(it, join(path, it.name), it.path) }
        val linked =
            links
                .filterKeys { parentOf(it) == at }
                .map { (link, target) ->
                    shown(checkNotNull(real.stat(target)), join(path, nameOf(link)), target)
                }
        val all = inside + linked
        val times = all.groupingBy { it.id }.eachCount()
        return all.map {
            it.copy(
                isBehindLink = behindLink,
                hasTwin = it.id != null && times.getValue(it.id) > 1,
            )
        }
    }

    override suspend fun stat(path: String): Entry? =
        real.stat(resolved(path))?.let { shown(it, path, resolved(path)) }

    override suspend fun read(path: String, offset: Long): InputStream =
        real.read(resolved(path), offset)

    override suspend fun delete(path: String) {
        val at = join(resolved(parentOf(path)), nameOf(path))
        if (takesLinks && links.remove(at) != null) return
        val folder = links[at] ?: at
        val holds = links.keys.any { parentOf(it) == folder }
        // STATUS_DIRECTORY_NOT_EMPTY, which tansu has as a file it couldn't read or write.
        if (holds || at in links && real.list(folder).isNotEmpty()) {
            throw FileSystemException.Unreadable(path)
        }
        if (links.remove(at) == null) real.delete(at)
    }

    /** Where [path] really is, through every link on the way. */
    private fun resolved(path: String): String =
        path
            .split('/')
            .filter { it.isNotEmpty() }
            .fold("/") { at, name -> join(at, name).let { links[it] ?: it } }

    /** [entry], which really is [at], as Samba shows it at [path]. */
    private fun shown(entry: Entry, path: String, at: String) =
        entry.copy(
            name = nameOf(path),
            path = path,
            isLink = false,
            id = at.takeIf { ids && entry.isFolder },
        )
}
