package io.github.frankgrobbelaar.tansu.files

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SharedFilesTest {
    private val resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver

    /**
     * An app that shares one file, knowing its [columns]. Asked for any other it does as told: it
     * leaves that column out, or it won't answer at all, as Android's media store won't.
     */
    private class OneFile(val columns: Map<String, Any>, val refuses: Boolean) : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<String>?,
            selection: String?,
            selectionArgs: Array<String>?,
            sortOrder: String?,
        ): Cursor {
            val asked = projection ?: columns.keys.toTypedArray()
            val known = asked.filter { it in columns }
            require(!refuses || known.size == asked.size) { "Invalid column" }
            return MatrixCursor(known.toTypedArray()).apply { addRow(known.map(columns::get)) }
        }

        override fun getType(uri: Uri): String? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            where: String?,
            args: Array<String>?,
        ) = 0
    }

    private suspend fun entryFrom(
        authority: String,
        columns: Map<String, Any>,
        refuses: Boolean,
    ): Entry {
        ShadowContentResolver.registerProviderInternal(authority, OneFile(columns, refuses))
        return SharedFiles(resolver).entries(listOf("content://$authority/1".toUri())).single()
    }

    private val named = mapOf(OpenableColumns.DISPLAY_NAME to "a.jpg", OpenableColumns.SIZE to 5L)

    @Test
    fun `a picture shared from Gallery comes with its date`() = runTest {
        val picture = named + ("date_modified" to 1_700_000_000L)

        val entry = entryFrom(MediaStore.AUTHORITY, picture, refuses = true)

        assertEquals("a.jpg" to 5L, entry.name to entry.size)
        assertEquals(1_700_000_000_000, entry.modified)
    }

    @Test
    fun `a document comes with its date`() = runTest {
        val document = named + ("last_modified" to 1_700_000_000_123L)

        assertEquals(1_700_000_000_123, entryFrom("docs", document, refuses = true).modified)
    }

    @Test
    fun `an app that doesn't say when a file changed still shares it by name and size`() = runTest {
        for (refuses in listOf(true, false)) {
            val entry = entryFrom("chat-$refuses", named, refuses)

            assertEquals("a.jpg" to 5L, entry.name to entry.size)
            assertEquals(0L, entry.modified)
        }
    }
}
