package io.github.frankgrobbelaar.tansu.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Telling a link on a share from the folder it shows as, by what a server says of its `..`. */
class SmbLinksTest {
    private val links = SmbLinks()

    /** The folders really there, by their paths, as the server says when it's asked. */
    private val folders =
        mutableMapOf(
            "/" to mark(1),
            "/Films" to mark(2),
            "/Shelf" to mark(3),
            "/Shelf/A" to mark(4),
        )
    private val asked = mutableListOf<String>()

    private fun mark(id: Long, date: Long = id) = FolderMark(id, date, date)

    /** Lists the folder at [path], which is [own], in the folder that's [above]. */
    private fun listed(path: String, own: FolderMark?, above: FolderMark?) =
        links.isLink(path, own, above) { asked ->
            this.asked += asked
            folders[asked]
        }

    /** Lists the share's top and a folder in it, as Browse does first. */
    private fun browse() {
        listed("/", own = mark(1), above = null)
        listed("/Shelf", own = mark(3), above = mark(1))
    }

    @Test
    fun `a folder is where it says it is, and a link isn't`() {
        browse()

        assertFalse(listed("/Shelf/A", own = mark(4), above = mark(3)))
        // Films is in the share's top, whatever leads to it.
        assertTrue(listed("/Shelf/films", own = mark(2), above = mark(1)))
        // What's in Films is in Films, by way of the link too.
        assertFalse(listed("/Shelf/films/New", own = mark(5), above = mark(2)))
    }

    @Test
    fun `an ordinary folder takes no asking, and a link is asked about once more`() {
        browse()
        listed("/Shelf/A", own = mark(4), above = mark(3))
        assertEquals(emptyList<String>(), asked)

        listed("/Shelf/films", own = mark(2), above = mark(1))
        assertEquals(listOf("/Shelf"), asked)
    }

    @Test
    fun `a folder put where another was met isn't taken for a link`() {
        browse()
        folders["/Shelf"] = mark(9)

        assertFalse(listed("/Shelf/A", own = mark(4), above = mark(9)))
    }

    @Test
    fun `a folder with two ids is known by its dates`() {
        browse()

        assertFalse(listed("/Shelf/A", own = mark(4), above = mark(33, date = 3)))
    }

    @Test
    fun `a link to the share's top is one, though the server won't say what that's in`() {
        browse()

        assertTrue(listed("/Shelf/A/top", own = mark(1), above = null))
        assertFalse(listed("/Shelf/A", own = mark(4), above = null))
    }

    @Test
    fun `a server that has never been right about it isn't believed`() {
        listed("/", own = mark(1), above = null)

        // Another id each time, that's no folder's.
        assertFalse(listed("/Shelf", own = mark(3), above = mark(70)))
        assertFalse(listed("/Shelf/A", own = mark(4), above = mark(71)))
        // Nor one that gives a folder as its own, or no ids at all.
        assertFalse(listed("/Films", own = mark(2), above = mark(2)))
        assertFalse(listed("/Films", own = null, above = null))
    }

    @Test
    fun `a folder above that can't be asked about leaves it at that`() {
        browse()
        folders -= "/Shelf"

        assertFalse(listed("/Shelf/films", own = mark(2), above = mark(1)))
    }
}
