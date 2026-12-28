package io.github.frankgrobbelaar.tansu.files

import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a folder's row says anything in it last changed, and how much it holds. */
@OptIn(ExperimentalCoroutinesApi::class)
class FolderDatesTest : RememberingFixture() {
    /** What the row for the folder [name] says now, in the folder at [path]. */
    private fun RememberingFileSystem.row(path: String, name: String) =
        remembered(path)?.first { it.name == name }

    @Test
    fun `a folder looked into says how much it holds, and when anything in it last changed`() =
        runTest {
            // Each folder's own date is from when it was made: only a file far down is new.
            disk
                .file("/Documents/House/Plans/roof.txt", "new")
                .file("/Documents/.hidden", "")
                .file("/Documents/tax.txt", "")
                .dated("/Documents", daysAgo(300))
                .dated("/Documents/tax.txt", daysAgo(200))
                .dated("/Documents/House", daysAgo(400))
                .dated("/Documents/House/Plans", daysAgo(400))
                .dated("/Documents/House/Plans/roof.txt", daysAgo(2))
                .folderAt("/Empty")
                .dated("/Empty", daysAgo(30))
            val files = remembering()

            val before = files.open("/").associateBy { it.name }
            assertNull(before.getValue("Documents").childCount)
            assertNull(before.getValue("Documents").changed)

            val found = files.lookedInto("/")
            assertEquals(2, found.getValue("Documents").childCount)
            assertEquals(daysAgo(2), found.getValue("Documents").changed)
            assertEquals(0, found.getValue("Empty").childCount)
            assertEquals(daysAgo(30), found.getValue("Empty").changed)
            // Known from then on, and every folder on the way opens at once.
            assertEquals(daysAgo(2), files.row("/", "Documents")?.changed)
            assertEquals(listOf("Plans"), files.remembered("/Documents/House")?.names())
        }

    @Test
    fun `a folder listed on the way to a date says how much it holds once it's shown`() = runTest {
        disk.file("/Photos/2024/a.jpg", "a").file("/Photos/2024/b.jpg", "b")
        val drawer = remembering()
        assertEquals(1, drawer.lookedInto("/").getValue("Photos").childCount)
        disk.listed.clear()

        assertEquals(2, drawer.lookedInto("/Photos").getValue("2024").childCount)
        // What it holds was known already, so that isn't asked for again.
        assertEquals(listOf("/Photos"), disk.listed)
    }

    @Test
    fun `it goes where things changed last, and stops at something from today`() = runTest {
        for (year in 2016..2025) {
            disk
                .file("/Photos/$year/03/a.jpg", "")
                .dated("/Photos/$year", daysAgo(400L + 2026 - year))
        }
        disk.file("/Photos/2026/12/b.jpg", "").dated("/Photos/2026", daysAgo(27))
        disk.dated("/Photos/2026/12", daysAgo(1))
        disk.dated("/Photos/2026/12/b.jpg", now.minusHours(1).millis())
        val files = remembering()

        val photos = files.lookedInto("/").getValue("Photos")

        assertEquals(now.minusHours(1).millis(), photos.changed)
        // Two at once by then, so the next newest comes along.
        val went = listOf("/", "/Photos", "/Photos/2026", "/Photos/2026/12", "/Photos/2025")
        assertEquals(went, disk.listed)
    }

    @Test
    fun `an exact look goes past the first thing from today, for the last`() = runTest {
        disk
            .file("/Photos/new/a.jpg", "")
            .file("/Photos/old/b.jpg", "")
            .dated("/Photos", daysAgo(9))
            .dated("/Photos/new", now.minusHours(5).millis())
            .dated("/Photos/new/a.jpg", now.minusHours(5).millis())
            .dated("/Photos/old", daysAgo(8))
            .dated("/Photos/old/b.jpg", now.minusHours(1).millis())
        val files = remembering()
        assertEquals(now.minusHours(5).millis(), files.lookedInto("/").getValue("Photos").changed)

        val rows = files.open("/")
        files.lookAhead(flowOf(rows), exact = true).collect()
        assertEquals(now.minusHours(1).millis(), files.row("/", "Photos")?.changed)

        // That's known from then on, and does for any look.
        assertEquals(emptyList<String>(), askedFor(files.lookAhead(flowOf(rows), exact = true)))
        assertEquals(emptyList<String>(), askedFor(files.lookAhead(flowOf(rows))))
    }

    @Test
    fun `today is the phone's own, from its midnight`() = runTest {
        now = ZonedDateTime.of(2026, 12, 28, 0, 30, 0, 0, ZoneId.of("Africa/Johannesburg"))
        disk.file("/After/Sub/a.jpg", "").dated("/After", now.minusMinutes(20).millis())
        disk.file("/Before/Sub/a.jpg", "").dated("/Before", now.minusMinutes(40).millis())
        val files = remembering()

        files.lookedInto("/")

        // Only the one from yesterday could hold something newer.
        assertEquals(listOf("/", "/After", "/Before", "/Before/Sub"), disk.listed.sorted())
    }

    private fun ZonedDateTime.millis() = toInstant().toEpochMilli()

    @Test
    fun `a folder that changed today itself is only listed, not gone into`() = runTest {
        disk.file("/Photos/2024/a.jpg", "").dated("/Photos", daysAgo(0))
        val files = remembering()

        assertEquals(daysAgo(0), files.lookedInto("/").getValue("Photos").changed)
        assertEquals(listOf("/", "/Photos"), disk.listed)
    }

    @Test
    fun `what's hidden, linked or dated in the future says nothing of when a folder changed`() =
        runTest {
            val ahead = now.plusYears(4).millis()
            disk
                .file("/Photos/.thumbnails/a.jpg", "")
                .file("/Photos/wrong clock.jpg", "")
                .file("/Elsewhere/new.jpg", "")
                .file("/Trip/a.jpg", "")
                .link("/Photos/link", "/Elsewhere")
                .dated("/Photos", daysAgo(50))
                .dated("/Photos/.thumbnails", daysAgo(1))
                .dated("/Photos/.thumbnails/a.jpg", daysAgo(1))
                .dated("/Photos/wrong clock.jpg", ahead)
                .dated("/Elsewhere", daysAgo(3))
                .dated("/Elsewhere/new.jpg", daysAgo(3))
                .dated("/Trip", ahead)
                .dated("/Trip/a.jpg", daysAgo(2))
            val files = remembering()

            val found = files.lookedInto("/")
            assertEquals(daysAgo(50), found.getValue("Photos").changed)
            assertEquals(daysAgo(2), found.getValue("Trip").changed)
            assertEquals(listOf("/", "/Elsewhere", "/Photos", "/Trip"), disk.listed.sorted())

            // Not once they're opened either.
            files.lookedInto("/Photos")
            files.open("/Photos/.thumbnails")
            files.open("/Photos/link")
            assertEquals(daysAgo(50), files.row("/", "Photos")?.changed)

            // Nor if tansu starts out in one, before it can have seen that it's a link.
            val anew = remembering()
            anew.open("/Photos/link")
            assertEquals(daysAgo(50), anew.lookedInto("/").getValue("Photos").changed)
        }

    @Test
    fun `it goes only so far to date one folder, and hundreds of files count for more`() = runTest {
        repeat(20) { disk.file("/Backups/$it/a.txt", "").dated("/Backups/$it", daysAgo(100L + it)) }
        disk.dated("/Backups", daysAgo(500)).dated("/Backups/19/a.txt", daysAgo(1))
        repeat(20) { disk.file("/Camera/$it/a.jpg", "").dated("/Camera/$it", daysAgo(200L + it)) }
        // What's straight in the folder itself is listed anyway, for how much it holds.
        repeat(900) { disk.file("/Camera/$it.jpg", "") }
        repeat(300) { disk.file("/Camera/0/$it.jpg", "") }
        val files = remembering(reach = 5)

        val found = files.lookedInto("/")
        assertEquals(daysAgo(100), found.getValue("Backups").changed)
        assertEquals(daysAgo(200), found.getValue("Camera").changed)
        assertEquals(5, disk.listed.count { it.startsWith("/Backups") })
        // The first in it, with hundreds of its own, counts for four: there's none to follow.
        assertEquals(2, disk.listed.count { it.startsWith("/Camera") })
    }

    @Test
    fun `a Samba link back up is gone into once`() = runTest {
        // Samba shows a link to a folder as the folder itself, with its id.
        val root = Entry("Media", "/Media", true, 0, daysAgo(9), id = "1")
        val looping =
            object : FileSystem by disk {
                override suspend fun list(path: String): List<Entry> {
                    disk.listed += path
                    return listOf(Entry("up", "$path/up", true, 0, daysAgo(9), id = "1"))
                }
            }
        val files = remembering(files = looping)

        files.lookAhead(flowOf(listOf(root))).collect()

        assertEquals(listOf("/Media"), disk.listed)
    }

    @Test
    fun `what a Samba link leads to says nothing of the folder the link is in`() = runTest {
        disk
            .file("/Album/a.jpg", "")
            .file("/Album/Day/b.jpg", "")
            .file("/Other/New/today.jpg", "")
            .dated("/Album", daysAgo(9))
            .dated("/Album/a.jpg", daysAgo(8))
            .dated("/Album/Day", daysAgo(7))
            .dated("/Album/Day/b.jpg", daysAgo(8))
            .dated("/Other", millis())
            .dated("/Other/New", millis())
            .dated("/Other/New/today.jpg", millis())
        val files = remembering(files = SambaShare(disk).link("/Album/other", "/Other"))

        // The folder it leads to changed today, and so did what's in it.
        assertEquals(daysAgo(7), files.lookedInto("/").getValue("Album").changed)

        // The link's own row goes by it, as it shows what's there; those above still don't.
        assertEquals(millis(), files.lookedInto("/Album").getValue("other").changed)
        files.open("/Album/other")
        files.open("/Album/other/New")
        assertEquals(daysAgo(7), files.row("/", "Album")?.changed)
    }

    @Test
    fun `where a link looks like a folder, a folder from today is looked into to be sure`() =
        runTest {
            disk
                .file("/Album/Day/b.jpg", "")
                .file("/Album/Old/c.jpg", "")
                .dated("/Album", daysAgo(9))
                .dated("/Album/Old", daysAgo(8))
                .dated("/Album/Day", millis())
                .dated("/Album/Day/b.jpg", daysAgo(8))
            val files = remembering(files = SambaShare(disk))
            val album = files.open("/")

            val asked = askedFor(files.lookAhead(flowOf(album)))

            assertEquals(listOf("/Album", "/Album/Day"), asked)
            assertEquals(millis(), files.filledIn(album).single().changed)
        }

    @Test
    fun `a closed folder goes by its own date, and the rest are looked into`() = runTest {
        disk
            .file("/Open/a.txt", "")
            .file("/Private/b.txt", "")
            .dated("/Open/a.txt", daysAgo(1))
            .dated("/Private", daysAgo(8))
        disk.failures["/Private"] = FileSystemException.AccessDenied("/Private")
        val files = remembering()

        val found = files.lookedInto("/")

        assertEquals(daysAgo(1), found.getValue("Open").changed)
        assertEquals(daysAgo(8), found.getValue("Private").changed)
        assertNull(found.getValue("Private").childCount)
    }

    /** What's asked of the disk for [look]. */
    private suspend fun askedFor(look: Flow<Unit>): List<String> {
        disk.listed.clear()
        look.collect()
        return disk.listed.toList()
    }

    @Test
    fun `what was found out lately stands, until it's doubted or its own date is another`() =
        runTest {
            val old = daysAgo(5)
            disk
                .file("/Photos/2026/a.jpg", "")
                .dated("/Photos/2026/a.jpg", old)
                .dated("/Photos", daysAgo(9))
            val files = remembering()
            val look = files.lookAhead(flowOf(files.open("/")))
            val everything = listOf("/Photos", "/Photos/2026")

            assertEquals(everything, askedFor(look))
            assertEquals(emptyList<String>(), askedFor(look))

            now = now.plus(299, ChronoUnit.SECONDS)
            assertEquals(emptyList<String>(), askedFor(look))
            now = now.plus(2, ChronoUnit.SECONDS)
            assertEquals(everything, askedFor(look))

            files.doubt()
            assertEquals(old, files.row("/", "Photos")?.changed)
            assertEquals(everything, askedFor(look))
            assertEquals(emptyList<String>(), askedFor(look))

            // Another computer put a file in it, which its own date shows.
            disk.file("/Photos/b.jpg", "").dated("/Photos", daysAgo(3))
            val rows = files.open("/")
            assertEquals(daysAgo(3), rows.single().changed)
            assertEquals(listOf("/Photos"), askedFor(files.lookAhead(flowOf(rows))))
            assertEquals(2, files.row("/", "Photos")?.childCount)
        }

    @Test
    fun `what tansu does far down shows on every folder above it`() = runTest {
        disk.file("/Photos/2026/a.jpg", "").file("/Photos/2026/b.jpg", "")
        for (path in listOf("/Photos", "/Photos/2026", "/Photos/2026/a.jpg")) {
            disk.dated(path, daysAgo(40))
        }
        val files = remembering()
        assertEquals(daysAgo(40), files.lookedInto("/").getValue("Photos").changed)
        files.lookedInto("/Photos")
        files.lookedInto("/Photos/2026")

        // An old file saved there keeps its date: only the folder's own says it was today.
        files.write("/Photos/2026/old.jpg").close()
        files.setModified("/Photos/2026/old.jpg", daysAgo(2_000))
        files.rename("/Photos/2026/old.jpg", "/Photos/2026/older.jpg")

        assertEquals(millis(), files.row("/", "Photos")?.changed)
        assertEquals(millis(), files.row("/Photos", "2026")?.changed)
        assertEquals(millis(), files.lookedInto("/").getValue("Photos").changed)
    }

    @Test
    fun `a row keeps up with what a job puts in its folder, without looking into it again`() =
        runTest {
            disk.file("/To/Trip/a.jpg", "").dated("/To/Trip", daysAgo(60)).folderAt("/Other")
            val files = remembering()
            assertEquals(1, files.lookedInto("/To").getValue("Trip").childCount)
            disk.listed.clear()
            fun row() = files.row("/To", "Trip")

            assertTrue(failureOf { files.createFolder("/To/Trip") } is FileSystemException.Exists)
            assertEquals(1 to daysAgo(60), row()?.run { childCount to changed })

            // Half written under a hidden name, then under its own.
            files.write("/To/Trip/.b").close()
            assertEquals(1 to millis(), row()?.run { childCount to changed })
            files.rename("/To/Trip/.b", "/To/Trip/b.jpg")
            files.createFolder("/To/Trip/Day 2")
            assertEquals(3, row()?.childCount)
            files.write("/To/Trip/.a").close()
            files.rename("/To/Trip/.a", "/To/Trip/a.jpg", replace = true)
            assertEquals(3, row()?.childCount)
            files.delete("/To/Trip/a.jpg")
            files.rename("/To/Trip/b.jpg", "/Other/b.jpg")
            assertEquals(1, row()?.childCount)

            // One whose answer was lost may have gone through, which a look tells.
            disk.lostAnswers += "/To/Trip/Day 2"
            assertTrue(failureOf { files.delete("/To/Trip/Day 2") } != null)
            assertEquals(1, row()?.childCount)
            assertEquals(emptyList<String>(), disk.listed)
            assertEquals(0, files.lookedInto("/To").getValue("Trip").childCount)
        }

    @Test
    fun `a folder that changes as it's looked into says how much it held until then`() = runTest {
        disk.file("/To/Trip/a.jpg", "").dated("/To/Trip", millis())
        val files = remembering()
        val rows = files.open("/To")
        val held = CompletableDeferred<Unit>().also { disk.gates["/To/Trip"] = it }
        val looking = launch { files.lookAhead(flowOf(rows)).collect() }
        testScheduler.runCurrent()
        files.write("/To/Trip/b.jpg").close()
        held.complete(Unit)
        looking.join()

        assertEquals(1, files.row("/To", "Trip")?.childCount)
        assertNull(files.remembered("/To/Trip"))
        assertEquals(2, files.lookedInto("/To").getValue("Trip").childCount)
    }

    @Test
    fun `a look that went by an old date of the folder's own is done again`() = runTest {
        disk.file("/To/Trip/a.jpg", "").dated("/To/Trip/a.jpg", daysAgo(3))
        disk.dated("/To/Trip", millis())
        val files = remembering()

        // A job is done filling it, and gives it its original's date.
        val filling = files.open("/To")
        files.setModified("/To/Trip", daysAgo(9))
        files.lookAhead(flowOf(filling)).collect()
        assertEquals(daysAgo(3), files.lookedInto("/To").getValue("Trip").changed)

        // Another computer did, and the folder was listed again before the look got to it.
        disk.dated("/To/Trip", millis())
        val filledElsewhere = files.open("/To")
        disk.dated("/To/Trip", daysAgo(9))
        files.open("/To")
        files.lookAhead(flowOf(filledElsewhere)).collect()
        assertEquals(daysAgo(3), files.lookedInto("/To").getValue("Trip").changed)
    }

    @Test
    fun `a listing on its way as a folder in it changes doesn't vouch for that one's date`() =
        runTest {
            disk.file("/Photos/2026/a.jpg", "").file("/Photos/2026/b.jpg", "")
            disk.dated("/Photos/2026", daysAgo(40)).dated("/Photos", daysAgo(40))
            val files = remembering()
            files.lookedInto("/")
            val held = CompletableDeferred<Unit>().also { disk.gates["/Photos"] = it }
            val listing = launch { files.open("/Photos") }
            testScheduler.runCurrent()
            files.delete("/Photos/2026/b.jpg")
            held.complete(Unit)
            listing.join()

            assertEquals(1, files.remembered("/Photos")?.size)
            assertEquals(millis(), files.lookedInto("/").getValue("Photos").changed)
        }

    @Test
    fun `a folder dated by a job as it's looked into doesn't go on saying today`() = runTest {
        assertEquals(daysAgo(900), datedAsItFills("/To", RememberingFileSystem.SERVER_REACH))
        // Nor when a look doesn't get to all of it.
        assertEquals(daysAgo(1_000), datedAsItFills("/Elsewhere", reach = 1))
    }

    /** What a folder in [to] says once a job has filled and dated it, looked into all the while. */
    private suspend fun TestScope.datedAsItFills(to: String, reach: Int): Long? {
        disk.folderAt(to).dated(to, daysAgo(10))
        val files = remembering(reach)
        files.createFolder("$to/Trip")
        files.createFolder("$to/Trip/Day 2")
        files.createFolder("$to/Trip/Day 2/Night")
        files.write("$to/Trip/Day 2/a.jpg").close()
        files.setModified("$to/Trip/Day 2/a.jpg", daysAgo(900))

        // Everything in it says it changed just now, until it's dated, the deepest first.
        for (path in listOf(to, "$to/Trip", "$to/Trip/Day 2")) files.lookedInto(path)
        files.setModified("$to/Trip/Day 2/Night", daysAgo(1_000))
        val rows = files.open(to)
        val held = CompletableDeferred<Unit>().also { disk.gates["$to/Trip"] = it }
        val looking = launch { files.lookAhead(flowOf(rows)).collect() }
        testScheduler.runCurrent()
        files.setModified("$to/Trip/Day 2", daysAgo(1_000))
        held.complete(Unit)
        looking.join()
        files.setModified("$to/Trip", daysAgo(2_000))

        return files.lookedInto(to).getValue("Trip").changed
    }

    @Test
    fun `something new seen in a folder dates the ones above it, though a look wouldn't find it`() =
        runTest {
            val (old, new) = daysAgo(50) to daysAgo(1)
            disk.file("/Backups/Other/a.txt", "").dated("/Backups/Other/a.txt", old)
            disk.file("/Backups/PC/Notes/b.txt", "").dated("/Backups/PC/Notes/b.txt", new)
            disk.dated("/Backups/Other", daysAgo(60))
            val files = remembering(reach = 2)
            assertEquals(old, files.lookedInto("/").getValue("Backups").changed)

            for (path in listOf("/Backups/PC", "/Backups/PC/Notes")) files.open(path)
            assertEquals(new, files.row("/", "Backups")?.changed)
            // However often it's looked into again.
            now = now.plusHours(1)
            assertEquals(new, files.lookedInto("/").getValue("Backups").changed)
            files.doubt()
            assertEquals(new, files.lookedInto("/").getValue("Backups").changed)

            // Until a look does get to all of it: another computer cleared the rest away since,
            // and gave them the dates they had, as one that mirrors a disk does.
            disk.delete("/Backups/Other/a.txt")
            disk.delete("/Backups/Other")
            disk.delete("/Backups/PC/Notes/b.txt")
            disk.delete("/Backups/PC/Notes")
            disk.dated("/Backups/PC", old).dated("/Backups", old)
            files.doubt()
            assertEquals(old, files.lookedInto("/").getValue("Backups").changed)
        }

    @Test
    fun `on a phone with thousands of folders, those in sight keep their dates`() = runTest {
        val phone =
            object : FileSystem by disk {
                override suspend fun list(path: String): List<Entry> {
                    disk.listed += path
                    val wide = if (path.count { it == '/' } < 3) 40 else 1
                    return (0 until wide).map {
                        Entry("$it", join(path, "$it"), true, 0, daysAgo(9L + it), childCount = 40)
                    }
                }
            }
        val files = remembering(RememberingFileSystem.PHONE_REACH, phone)

        val found = files.lookedInto("/")
        assertEquals(40, found.values.count { it.newest != null })
        assertEquals(emptyList<String>(), askedFor(files.lookAhead(flowOf(found.values.toList()))))
    }
}
