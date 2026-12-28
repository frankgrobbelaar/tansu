package io.github.frankgrobbelaar.tansu.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Telling a link on a share from the folder it shows as, by what a server says of its folders. */
class SmbLinksTest {
    private val links = SmbLinks()
    private val server = Server()

    /** A server that says where its [folders] are, and what they're in unless it's [vague]. */
    private class Server : FolderLookup {
        /** The folders really there, by their paths. */
        val folders =
            mutableMapOf(
                "/" to mark(1),
                "/Films" to mark(2),
                "/Shelf" to mark(3),
                "/Shelf/A" to mark(4),
            )

        /** Each link, to the folder it leads to. */
        val links = mutableMapOf<String, String>()

        /** Files, and other things that aren't folders. */
        val files = mutableSetOf<String>()

        /** The `..` it gives for any folder, if it isn't the one that's in. */
        var vague: FolderMark? = null

        /** The folders it was asked about, and those it was asked to list. */
        val asked = mutableListOf<String>()
        val looked = mutableListOf<String>()

        override fun at(path: String): FolderMark? {
            asked += path
            return folders[real(path)]
        }

        override fun listed(path: String): FolderListing? {
            looked += path
            return listing(path)
        }

        fun listing(path: String): FolderListing? {
            val at = real(path)
            val own = folders[at] ?: return null
            val inside = (folders.keys + links.keys).filter { it != "/" && parentOf(it) == at }
            return FolderListing(
                own = own,
                above = if (at == "/") null else vague ?: folders[parentOf(at)],
                names = (inside + files.filter { parentOf(it) == at }).map(::nameOf),
                folders = inside.map(::nameOf),
            )
        }

        private fun real(path: String): String =
            path
                .split('/')
                .filter { it.isNotEmpty() }
                .fold("/") { at, name ->
                    join(at, name).let { links[it] ?: it }
                }
    }

    /** Lists the folder at [path], as the server does. */
    private fun listed(path: String) =
        links.isLink(path, checkNotNull(server.listing(path)), server)

    /** Lists the folder at [path], which is [own], in the folder that's [above]. */
    private fun listed(path: String, own: FolderMark?, above: FolderMark?) =
        links.isLink(path, FolderListing(own, above, emptyList(), emptyList()), server)

    /** Lists the share's top and a folder in it, as Browse does first. */
    private fun browse() {
        listed("/")
        listed("/Shelf")
        server.asked.clear()
    }

    @Test
    fun `a folder is where it says it is, and a link isn't`() {
        server.links["/Shelf/films"] = "/Films"
        server.folders["/Films/New"] = mark(5)
        browse()

        assertFalse(listed("/Shelf/A"))
        // Films is in the share's top, whatever leads to it.
        assertTrue(listed("/Shelf/films"))
        // What's in Films is in Films, by way of the link too.
        assertFalse(listed("/Shelf/films/New"))
    }

    @Test
    fun `an ordinary folder takes no asking, and a link is asked about once more`() {
        server.links["/Shelf/films"] = "/Films"
        browse()
        listed("/Shelf/A")
        assertEquals(emptyList<String>(), server.asked)

        listed("/Shelf/films")
        assertEquals(listOf("/Shelf"), server.asked)
        assertEquals(emptyList<String>(), server.looked)
    }

    @Test
    fun `a folder put where another was met isn't taken for a link`() {
        browse()
        server.folders["/Shelf"] = mark(9)

        assertFalse(listed("/Shelf/A"))
    }

    @Test
    fun `a folder with two ids is known by its dates`() {
        browse()

        assertFalse(listed("/Shelf/A", own = mark(4), above = mark(33, date = 3)))
    }

    @Test
    fun `a link to the share's top is one, though the server won't say what that's in`() {
        server.links["/Shelf/A/top"] = "/"
        browse()

        assertTrue(listed("/Shelf/A/top"))
        assertFalse(listed("/Shelf/A", own = mark(4), above = null))
    }

    @Test
    fun `a server that has never been right about it isn't believed`() {
        // Another id, that's no folder's.
        server.vague = mark(70)
        listed("/")

        assertFalse(listed("/Shelf"))
        assertFalse(listed("/Shelf/A"))
        // Nor one that gives a folder as its own, or no ids at all.
        assertFalse(listed("/Films", own = mark(2), above = mark(2)))
        assertFalse(listed("/Films", own = null, above = null))
    }

    @Test
    fun `a server that's never right is put to the test once`() {
        server.vague = mark(70)
        listed("/Shelf")
        assertTrue(server.looked.isNotEmpty())
        server.looked.clear()

        listed("/Shelf/A")
        listed("/Films")

        assertEquals(emptyList<String>(), server.looked)
    }

    @Test
    fun `a link met before anything else is known by the folder it's in`() {
        server.links["/Shelf/films"] = "/Films"

        assertTrue(listed("/Shelf/films"))
    }

    @Test
    fun `a link met first at the share's top is known by a folder in it, or one beside it`() {
        server.folders["/Shelf/A/B"] = mark(5)
        server.links["/a"] = "/Shelf/A"
        assertTrue(listed("/a"))

        val others = SmbLinks()
        server.links["/b"] = "/Shelf/A/B"
        assertTrue(others.isLink("/b", checkNotNull(server.listing("/b")), server))
    }

    @Test
    fun `a folder above that can't be asked about leaves it at that`() {
        server.links["/Shelf/films"] = "/Films"
        browse()
        server.folders -= "/Shelf"

        assertFalse(listed("/Shelf/films", own = mark(2), above = mark(1)))
    }

    @Test
    fun `what opens under its own name is itself`() {
        assertFalse(links.wentThrough("/Shelf/a.txt", "/Shelf/a.txt", server))
        assertFalse(links.wentThrough("/Shelf/a.txt", "/shelf/A.TXT", server))
        assertEquals(emptyList<String>(), server.asked)
    }

    @Test
    fun `what opens as something elsewhere is a link to that`() {
        server.files += setOf("/Films/a.mkv", "/Shelf/2026")

        assertTrue(links.wentThrough("/Shelf/a.mkv", "/Films/a.mkv", server))
        assertTrue(links.wentThrough("/Shelf/latest", "/Shelf/2026", server))
        assertTrue(links.wentThrough("/Shelf/films", "/Films", server))
        assertTrue(links.wentThrough("/Shelf/top", "/", server))
    }

    @Test
    fun `what's in a folder reached through a link is no link for that`() {
        server.links["/Shelf/films"] = "/Films"
        server.files += setOf("/Films/a.mkv", "/Films/b.mkv")

        assertFalse(links.wentThrough("/Shelf/films/a.mkv", "/Films/a.mkv", server))
        assertTrue(links.wentThrough("/Shelf/films/a.mkv", "/Films/b.mkv", server))
    }

    @Test
    fun `a name that Windows wouldn't take, listed as another, is no link`() {
        server.files += "/Shelf/A8VXP~X.TXT"

        assertFalse(links.wentThrough("/Shelf/A8VXP~X.TXT", "/Shelf/a: b.txt", server))
    }

    @Test
    fun `a server that names things from its disk's top says nothing by it`() {
        assertFalse(links.wentThrough("/Shelf/a.txt", "/Shares/Media/Shelf/a.txt", server))
    }
}

private fun mark(id: Long, date: Long = id) = FolderMark(id, date, date)
