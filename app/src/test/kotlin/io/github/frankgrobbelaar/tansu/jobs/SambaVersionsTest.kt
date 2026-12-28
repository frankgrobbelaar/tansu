package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.MemoryFileSystem
import io.github.frankgrobbelaar.tansu.files.SambaServer
import io.github.frankgrobbelaar.tansu.files.parentOf
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Links on real Samba servers, old and new. Each goes about a link its own way, and so does one
 * whose links may lead out of the share, as `wide links` has it. Whatever is deleted, moved or
 * renamed, what a link leads to has to stay as it is; whether the link itself goes is up to what
 * the server can do. Only where there's Docker for a server.
 */
@RunWith(Parameterized::class)
class SambaVersionsTest(private val version: String, private val wideLinks: Boolean) {
    private val files = samba.connect()
    private val phone = MemoryFileSystem().folderAt("/Download")
    private val download = Where("phone", "/Download", "Phone", "Phone › Download")

    /** From 4.22 on, Samba can be told to go about a link itself. */
    private val takesLinks = version == NEW && !wideLinks

    /** For a while before that, it always went about what the link leads to. */
    private val goesThrough = version == BETWEEN && !wideLinks

    /** Links to a folder with a file in it, an empty one and a file, and the things themselves. */
    @Before
    fun layOut() {
        samba.run(
            "rm -rf Kept Links Backups Made && mkdir -p Kept/full Kept/empty Links && " +
                "printf film > Kept/full/a.mkv && printf note > Kept/note.txt && " +
                "(cd Links && ln -s ../Kept/full ../Kept/empty ../Kept/note.txt .) && $SETTLED"
        )
    }

    @After fun hangUp() = files.close()

    @Test
    fun `a link is deleted by itself, or not at all`() {
        val expected =
            when {
                takesLinks -> mapOf("empty" to null, "full" to null, "note.txt" to null)
                goesThrough -> mapOf("empty" to "Link", "full" to "Link", "note.txt" to "Link")
                // As a folder, the link won't go: it isn't one.
                wideLinks -> mapOf("empty" to "Link", "full" to "Unreadable", "note.txt" to null)
                else -> mapOf("empty" to null, "full" to "Unreadable", "note.txt" to null)
            }

        val became = LINKS.associateWith { tried { files.delete("/Links/$it") } }

        assertEquals(expected, became)
        assertEquals(KEPT, tree("Kept"))
        assertEquals(LINKS.filter { became[it] != null }, links())
    }

    @Test
    fun `a link is renamed by itself, or not at all`() {
        val expected = LINKS.associateWith { if (goesThrough) "Link" else null }

        val became = LINKS.associateWith { tried { files.rename("/Links/$it", "/Links/$it 2") } }

        assertEquals(expected, became)
        assertEquals(KEPT, tree("Kept"))
        assertEquals(LINKS.map { if (goesThrough) it else "$it 2" }, links())
    }

    @Test
    fun `a link leaves what it leads to alone whatever that's called`() {
        // Names Windows couldn't take, which Samba lists as others and can't be asked for by, and
        // one that differs from its link's only in capital letters.
        samba.run(
            "mkdir 'Kept/c: d' Links/R.E.M. && printf film > 'Kept/c: d/b.mkv' && " +
                "printf song > Links/R.E.M./c.mp3 && printf text > Links/readme && cd Links && " +
                "ln -s '../Kept/c: d/b.mkv' film && ln -s R.E.M. band && ln -s readme README && " +
                SETTLED
        )
        val names = listOf("film", "band", "README")
        val real = "find Kept Links -type f | sort"
        val before = samba.run(real)

        val renamed = names.associateWith { tried { files.rename("/Links/$it", "/Links/$it 2") } }
        val now = names.map { if (goesThrough) it else "$it 2" }
        val deleted = now.map { tried { files.delete("/Links/$it") } }

        assertEquals(before, samba.run(real))
        assertEquals(names.associateWith { if (goesThrough) "Link" else null }, renamed)
        val expected =
            when {
                takesLinks -> listOf(null, null, null)
                goesThrough -> listOf("Link", "Link", "Link")
                else -> listOf(null, "Unreadable", null)
            }
        assertEquals(expected, deleted)
    }

    @Test
    fun `folders made at once are told apart, though a server may give them one id`() {
        val made = 0..19
        runBlocking {
            files.createFolder("/Made")
            for (n in made) {
                files.createFolder("/Made/$n")
                files.createFolder("/Made/$n/in")
            }
        }
        samba.run(
            "mkdir Links/made && for n in ${made.joinToString(" ")}; do " +
                "touch Made/\$n/in/a && ln -s ../../Made/\$n/in Links/made/\$n; done && $OWNED"
        )
        val before = tree("Made")

        val left = ran { copy(listOf(picked("/Made")), at("/Made"), download, emptyMap()) }
        ran { delete(listOf(picked("/Links/made")), at("/Links/made")) }

        assertEquals(emptyMap<String, Failure.Reason>(), left)
        assertEquals(made.count(), phone.paths().count { it.endsWith("/in/a") })
        assertEquals(before, tree("Made"))
    }

    @Test
    fun `what isn't a link goes whatever its name`() {
        // Samba lists what Windows couldn't take under names of its own.
        val names = "'a: b.txt' 'dot.' 'ends in a space ' 'ü.txt' 'A Long Name.TXT'"
        samba.run("mkdir Kept/odd && cd Kept/odd && touch $names && mkdir 'c: d' && $SETTLED")
        val odd = runBlocking { files.list("/Kept/odd") }
        val renamed = odd.associate { it.name to tried { files.rename(it.path, "${it.path} 2") } }
        val left = runBlocking { files.list("/Kept/odd") }
        val deleted = left.associate { it.name to tried { files.delete(it.path) } }

        assertEquals(6, odd.size)
        assertEquals(odd.associate { it.name to null }, renamed)
        assertEquals(left.associate { it.name to null }, deleted)
        assertEquals(KEPT + "Kept/odd", tree("Kept"))
    }

    @Test
    fun `what's in a folder that a link leads to can be renamed and deleted there`() {
        val renamed = tried { files.rename("/Links/full/a.mkv", "/Links/full/b.mkv") }
        assertEquals(KEPT - "Kept/full/a.mkv" + "Kept/full/b.mkv", tree("Kept"))
        val deleted = tried { files.delete("/Links/full/b.mkv") }

        assertEquals(listOf(null, null), listOf(renamed, deleted))
        assertEquals(KEPT - "Kept/full/a.mkv", tree("Kept"))
        assertEquals(LINKS, links())
    }

    @Test
    fun `a folder is deleted without what the links in it lead to`() {
        samba.run("mkdir Links/in && touch Links/in/b.jpg && ln -s .. Links/in/up && $SETTLED")
        val expected =
            when {
                takesLinks -> emptySet()
                goesThrough -> setOf("Links/empty", "Links/full", "Links/note.txt", "Links/in/up")
                wideLinks -> setOf("Links/empty", "Links/full", "Links/in/up")
                else -> setOf("Links/full", "Links/in/up")
            }

        val stayed = ran { delete(listOf(picked("/Links")), at("/Links")) }

        assertEquals(KEPT, tree("Kept"))
        assertEquals(expected.associate { "/$it" to Failure.Reason.Link }, stayed)
        // With the folders they're in.
        val holding = if (takesLinks) emptySet() else setOf("Links", "Links/in")
        assertEquals((expected + holding).toSortedSet(), tree("Links"))
    }

    @Test
    fun `a folder is moved without what the links in it lead to`() {
        val stayed = ran { move(listOf(picked("/Links")), at("/Links"), download, emptyMap()) }

        assertEquals(KEPT, tree("Kept"))
        assertEquals(Failure.Reason.Link, stayed["/Links/full"])
        assertEquals("note", phone.text("/Download/Links/note.txt"))
        assertEquals(null, phone.text("/Download/Links/full/a.mkv"))
    }

    @Test
    fun `a link picked itself is taken for one before anything's been browsed`() {
        val stayed = ran { delete(listOf(picked("/Links/full")), at("/Links/full")) }
        val expected = if (takesLinks) emptyMap() else mapOf("/Links/full" to Failure.Reason.Link)

        assertEquals(KEPT, tree("Kept"))
        assertEquals(expected, stayed)
    }

    @Test
    fun `a link to the folder beside it doesn't empty that, whichever is picked`() {
        samba.run("mkdir -p Backups/2026 && touch Backups/2026/b && ln -s 2026 Backups/latest")
        samba.run(SETTLED)
        val backup = setOf("Backups", "Backups/2026", "Backups/2026/b")

        val moved = ran { move(listOf(picked(LATEST)), at(LATEST), download, emptyMap()) }
        val real = ran { delete(listOf(picked("/Backups/2026")), at(LATEST)) }
        assertEquals((backup + "Backups/latest").toSortedSet(), tree("Backups"))
        val link = ran { delete(listOf(picked(LATEST)), at(LATEST)) }

        assertEquals(mapOf(LATEST to Failure.Reason.Twin), moved)
        assertEquals(mapOf("/Backups/2026" to Failure.Reason.Twin), real)
        val why = if (goesThrough) Failure.Reason.Link else Failure.Reason.Twin
        assertEquals(if (takesLinks) emptyMap() else mapOf(LATEST to why), link)
        val left = if (takesLinks) backup else backup + "Backups/latest"
        assertEquals(left.toSortedSet(), tree("Backups"))
    }

    @Test
    fun `a folder and the link to it beside it stay behind as what they're in is moved`() {
        samba.run("mkdir -p Backups/2026 && touch Backups/a Backups/2026/b")
        samba.run("ln -s 2026 Backups/latest && $SETTLED")
        val stayed = ran { move(listOf(picked("/Backups")), at("/Backups"), download, emptyMap()) }

        val both = setOf("/Backups/2026", LATEST)
        assertEquals(both.associateWith { Failure.Reason.Twin }, stayed)
        val left = setOf("Backups", "Backups/2026", "Backups/2026/b", "Backups/latest")
        assertEquals(left.toSortedSet(), tree("Backups"))
        assertEquals("", phone.text("/Download/Backups/a"))
    }

    /** What [act] fails with; null if it doesn't. */
    private fun tried(act: suspend () -> Unit): String? = runBlocking {
        try {
            act()
            null
        } catch (e: FileSystemException) {
            e::class.simpleName
        }
    }

    /** Runs the job that's [started], and gives what stayed, by its path, and why. */
    private fun ran(started: Jobs.() -> Long): Map<String, Failure.Reason> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val drawers =
            listOf(
                Drawer("nas", "NAS", Drawer.Kind.Smb, "/", files),
                Drawer("phone", "Phone", Drawer.Kind.Phone, "/", phone),
            )
        try {
            val jobs = Jobs(MutableStateFlow(drawers), scope)
            val id = jobs.started()
            val done = runBlocking {
                withTimeout(1.minutes) {
                    jobs.all.mapNotNull { all -> all.find { it.id == id && !it.active } }.first()
                }
            }
            return done.failures.associate { it.path to it.reason }
        } finally {
            scope.cancel()
        }
    }

    /** What's at [path], as Browse would have had it before Android ended tansu. */
    private fun picked(path: String): Entry =
        samba.connect().use { before -> checkNotNull(runBlocking { before.stat(path) }) }

    /** Where [path] is. */
    private fun at(path: String) = Where("nas", parentOf(path), "NAS", "NAS")

    /** Everything in [folder], by itself, as the server has it. */
    private fun tree(folder: String) =
        samba
            .run("if [ -e $folder ]; then find $folder; fi")
            .lines()
            .filter { it != "" }
            .toSortedSet()

    /** The names of what are still links in Links. */
    private fun links() =
        samba.run("find Links -type l").lines().filter { it != "" }.map { it.drop(6) }.sorted()

    companion object {
        /** Can give folders that were made at once one id. */
        private const val OLDEST = "4.15.2"

        /** Before 4.20, Samba went about a link by its own name. */
        private const val OLD = "4.19.9"
        private const val BETWEEN = "4.21.4"
        private const val NEW = "4.23.15"

        /** Has all of it be sam's, links too. */
        private const val OWNED = "chown -hR sam:sam /media"

        /**
         * That, all with one date too, as what's out of one archive has: it tells nothing apart.
         */
        private const val SETTLED =
            "find /media ! -type l -exec touch -d '2026-01-01 00:00' {} + && $OWNED"
        private const val LATEST = "/Backups/latest"
        private val LINKS = listOf("empty", "full", "note.txt")
        private val KEPT =
            sortedSetOf("Kept", "Kept/empty", "Kept/full", "Kept/full/a.mkv", "Kept/note.txt")
        private lateinit var samba: SambaServer

        @JvmStatic
        @Parameterized.Parameters(name = "{0}, wide links: {1}")
        fun servers() =
            listOf(OLDEST, OLD, BETWEEN, NEW).flatMap { version ->
                listOf(false, true).map { wideLinks -> arrayOf<Any>(version, wideLinks) }
            }

        @JvmStatic
        @Parameterized.BeforeParam
        fun startServer(version: String, wideLinks: Boolean) {
            samba = SambaServer(version, wideLinks)
        }

        @JvmStatic
        @Parameterized.AfterParam
        fun stopServer() {
            if (::samba.isInitialized) samba.close()
        }
    }
}
