package io.github.frankgrobbelaar.tansu.files

import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Telling a link on a share from the folder it shows as, by what a server says of its folders. */
class SmbLinksTest {
    private val time = TestTimeSource()
    private val links = SmbLinks(time)
    private val server = Server()

    /**
     * A server that says where its [folders] are, and what they're in unless it's [vague]. As Samba
     * 4.21 does, it [follows] a link to open what that leads to, and names what it opens by where
     * that really is. It lists a name that Windows wouldn't take as another, and can't be asked for
     * it by its own.
     */
    private class Server : FolderLookup {
        /** The folders really there, by their paths. */
        val folders =
            mutableMapOf(
                "/" to mark(1),
                "/Films" to mark(2),
                "/Shelf" to mark(3),
                "/Shelf/A" to mark(4),
            )

        /** Each link, to the folder or file it leads to. */
        val links = mutableMapOf<String, String>()

        /** The files really there, with their ids. */
        val files = mutableMapOf<String, Long>()

        /** Folders that links may lead into, but that aren't on the share. */
        val outside = mutableSetOf<String>()

        /** The `..` it gives for any folder, if it isn't the one that's in. */
        var vague: FolderMark? = null

        /** Whether it opens what a link leads to, or the link itself, as Samba does before 4.20. */
        var follows = true

        /** Where the paths it has for things start from, if not from the share's top. */
        var top = ""

        /** The folders it was asked about, and those it was asked to list. */
        val asked = mutableListOf<String>()
        val looked = mutableListOf<String>()

        override fun at(path: String): FolderMark? {
            asked += path
            return folders[real(path)]
        }

        override fun named(path: String): String? {
            asked += path
            return if (real(path) in folders) opened(path) else null
        }

        override fun listed(path: String): FolderListing? {
            looked += path
            return listing(path)
        }

        fun listing(path: String): FolderListing? {
            val at = real(path) ?: return null
            val own = folders[at] ?: return null
            return FolderListing(
                own = own,
                above = if (at == "/") null else vague ?: folders[parentOf(at)],
                inside =
                    inside(at).map {
                        val to = links[it] ?: it
                        val id = folders[to]?.id ?: files.getValue(to)
                        Listed(shown(nameOf(it)), id, isFolder = to in folders)
                    },
            )
        }

        /** The path it has for what it opens at [path]. */
        fun opened(path: String): String {
            val at = if (follows) real(path) else found(path)
            return top + checkNotNull(at) { "Nothing at $path" }
        }

        /** [path] as it's listed, and can be asked for. */
        fun shownAt(path: String) =
            path
                .split('/')
                .filter { it.isNotEmpty() }
                .fold("/") { at, name -> join(at, shown(name)) }

        private fun inside(folder: String) =
            (folders.keys + links.keys + files.keys - outside).filter {
                it != "/" && parentOf(it) == folder
            }

        private fun shown(name: String) =
            if (':' in name || name.endsWith('.')) "${name.hashCode().toUInt()}~X" else name

        /** What's at [path] through every link on the way, and what it leads to if it's one. */
        private fun real(path: String): String? = found(path)?.let { links[it] ?: it }

        /** What's at [path] through every link on the way, in small letters or capitals. */
        private fun found(path: String): String? {
            if (path == "/") return path
            val name = nameOf(path)
            val there = real(parentOf(path))?.let(::inside).orEmpty()
            return there.find { shown(nameOf(it)) == name }
                ?: there.find { shown(nameOf(it)).equals(name, ignoreCase = true) }
        }
    }

    /** Lists the folder at [path], as the server does. */
    private fun listed(path: String) =
        links.isLink(path, checkNotNull(server.listing(path)), server)

    /** Lists the folder at [path], which is [own], in the folder that's [above]. */
    private fun listed(path: String, own: FolderMark?, above: FolderMark?) =
        links.isLink(path, FolderListing(own, above, emptyList()), server)

    /** Lists the share's top and a folder in it, as Browse does first. */
    private fun browse() {
        listed("/")
        listed("/Shelf")
        server.asked.clear()
    }

    /** Whether the server goes through a link as it opens [path], which is what's listed. */
    private fun wentThrough(path: String) = links.wentThrough(path, server.opened(path), server)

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
    fun `folders with the same dates, as out of one archive, are told apart by their ids`() {
        server.folders["/Films/New"] = mark(5)
        server.folders.replaceAll { _, folder -> mark(folder.id, date = 0) }
        server.links["/Shelf/new"] = "/Films/New"
        browse()

        assertFalse(listed("/Shelf/A"))
        assertTrue(listed("/Shelf/new"))
    }

    @Test
    fun `folders with one id, as they were made at once, are told apart by their dates`() {
        server.folders += mapOf("/Show" to mark(-7, date = 20), "/Show/One" to mark(-7, date = 21))
        server.folders["/Shelf"] = mark(-7, date = 22)
        server.links["/Shelf/one"] = "/Show/One"
        browse()

        assertFalse(listed("/Show/One"))
        assertTrue(listed("/Shelf/one"))
    }

    @Test
    fun `a folder is an entry's by its id, and by its date as well where that's what its id is`() {
        assertEquals("281474976710677", FolderMark.of(281_474_976_710_677, 1, 1)?.entryId)
        // None, and the id that isn't one.
        assertNull(FolderMark.of(0, 1, 1))
        assertNull(FolderMark.of(-1, 1, 1))
        assertEquals(mark(-7, date = 20).entryId, mark(-7, date = 20).entryId)
        assertNotEquals(mark(-7, date = 20).entryId, mark(-7, date = 21).entryId)
    }

    @Test
    fun `a link to the share's top is one, though the server won't say what that's in`() {
        server.links["/Shelf/A/top"] = "/"
        browse()

        assertTrue(listed("/Shelf/A/top"))
        assertFalse(listed("/Shelf/A", own = mark(4), above = null))
        // Nor if it says it's in itself, as some do of any folder.
        assertTrue(listed("/Shelf/A/top", own = mark(1), above = mark(1)))
        assertFalse(listed("/Shelf/A", own = mark(4), above = mark(4)))
    }

    @Test
    fun `a server that's wrong about it isn't believed`() {
        // Another id, that's no folder's.
        server.vague = mark(70)
        listed("/")

        assertFalse(listed("/Shelf"))
        assertFalse(listed("/Shelf/A"))
        // Nor one that gives no ids at all.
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
    fun `a link is one on a share of nothing but links to disks elsewhere`() {
        server.folders.clear()
        server.folders += mapOf("/" to mark(1), "/mnt" to mark(50), "/mnt/1" to mark(51))
        server.folders["/mnt/2"] = mark(52)
        server.outside += "/mnt"
        server.links += mapOf("/disk1" to "/mnt/1", "/disk2" to "/mnt/2")
        // With no folder on either disk, nothing shows whether the server's right.
        assertTrue(listed("/disk2"))

        // One on the other disk does.
        server.folders["/mnt/1/Films"] = mark(53)
        assertTrue(SmbLinks().isLink("/disk2", checkNotNull(server.listing("/disk2")), server))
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
        server.files["/Shelf/a.txt"] = 11

        assertFalse(wentThrough("/Shelf/a.txt"))
        assertEquals(emptyList<String>(), server.asked + server.looked)
    }

    @Test
    fun `what opens as something elsewhere, or beside it, is a link to that`() {
        server.files += mapOf("/Films/a.mkv" to 11, "/Shelf/2026" to 12)
        server.links +=
            mapOf(
                "/Shelf/a.mkv" to "/Films/a.mkv",
                "/Shelf/latest" to "/Shelf/2026",
                "/Shelf/films" to "/Films",
                "/Shelf/top" to "/",
            )

        for (link in server.links.keys) assertTrue(link, wentThrough(link))
        assertFalse(wentThrough("/Shelf/2026"))
    }

    @Test
    fun `what's in a folder reached through a link is no link for that`() {
        server.files += mapOf("/Films/a.mkv" to 11, "/Films/b.mkv" to 12)
        server.links += mapOf("/Shelf/films" to "/Films", "/Films/c.mkv" to "/Films/b.mkv")

        assertFalse(wentThrough("/Shelf/films/a.mkv"))
        assertTrue(wentThrough("/Shelf/films/c.mkv"))
    }

    @Test
    fun `what's in there is no link either where a link opens under its own name`() {
        server.follows = false
        server.files["/Films/a.mkv"] = 11
        server.links["/Shelf/films"] = "/Films"

        assertFalse(wentThrough("/Shelf/films"))
        assertFalse(wentThrough("/Shelf/films/a.mkv"))
    }

    @Test
    fun `a link is one whatever the name of what it leads to`() {
        // Names Windows wouldn't take: that of a folder the film's in, and those of an album here
        // and one elsewhere.
        server.folders +=
            mapOf(
                "/Films/Alien: Covenant" to mark(5),
                "/Shelf/R.E.M." to mark(6),
                "/Films/R.E.M." to mark(7),
            )
        server.files["/Films/Alien: Covenant/a.mkv"] = 11
        server.links +=
            mapOf(
                "/Shelf/alien.mkv" to "/Films/Alien: Covenant/a.mkv",
                "/Shelf/rem" to "/Shelf/R.E.M.",
                "/Shelf/rem 2" to "/Films/R.E.M.",
            )

        for (link in server.links.keys) assertTrue(link, wentThrough(link))
    }

    @Test
    fun `what's listed under another name, as Windows wouldn't take its own, is no link`() {
        server.folders["/Films/Alien: Covenant"] = mark(5)
        server.files +=
            mapOf("/Shelf/a: b.txt" to 11, "/Films/Alien: Covenant/a.mkv" to 12, "/Films/c" to 13)
        val listed = (server.files.keys + "/Films/Alien: Covenant").map(server::shownAt)

        for (path in listed) assertFalse(path, wentThrough(path))
    }

    @Test
    fun `a link that differs from what it leads to in small and capital letters is one`() {
        server.files["/Shelf/readme"] = 11
        server.links["/Shelf/README"] = "/Shelf/readme"

        assertTrue(wentThrough("/Shelf/README"))
        assertFalse(wentThrough("/Shelf/readme"))
        // Nothing has just this name, so it's the file that opens.
        server.links.clear()
        time += 1.minutes
        assertFalse(wentThrough("/Shelf/README"))
    }

    @Test
    fun `a server may have its paths from its disk's top`() {
        server.top = "/Shares/Media"
        server.files += mapOf("/Shelf/a.txt" to 11, "/Films/b.mkv" to 12)
        server.links["/Shelf/b.mkv"] = "/Films/b.mkv"

        assertFalse(wentThrough("/Shelf/a.txt"))
        assertTrue(wentThrough("/Shelf/b.mkv"))
    }

    @Test
    fun `a folder of files with such names is looked into once, for a while`() {
        val files = (0L..2L).map { "/Shelf/10:1$it.mp4" }
        server.files += files.associateWith { it.hashCode().toLong() }
        val listed = files.map(server::shownAt)

        listed.forEach(::wentThrough)
        assertEquals(listOf("/Shelf"), server.looked)

        // One that's come since is looked for afresh, and so are all once that's a while ago.
        server.files["/Shelf/11:00.mp4"] = 14
        assertFalse(wentThrough(server.shownAt("/Shelf/11:00.mp4")))
        assertEquals(2, server.looked.size)
        time += 1.minutes
        listed.forEach(::wentThrough)
        assertEquals(3, server.looked.size)
    }

    @Test
    fun `what can't be told is taken for a link`() {
        server.files["/Films/a.mkv"] = 11

        assertTrue(links.wentThrough("/Gone/a.mkv", "/Films/a.mkv", server))
    }
}

private fun mark(id: Long, date: Long = id) = FolderMark(id, date, date)
