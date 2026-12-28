package io.github.frankgrobbelaar.tansu.ui.viewer

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.ui.theme.TansuTheme
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which pictures come down as they're swiped through, and in what order. */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
class PictureScreenTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The pictures whose thumbnails were asked for, and those asked for whole, in order. */
    private val thumbnails = CopyOnWriteArrayList<String>()
    private val whole = CopyOnWriteArrayList<String>()

    /** Holds a picture back until the test lets it come, or fail. */
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /** Holds every thumbnail back, once a test sets it. */
    @Volatile private var thumbnailsWait: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        val picture = ImageFetchResult(ColorImage(), isSampled = false, DataSource.NETWORK)
        val thumbnailFetcher =
            Fetcher.Factory<DrawerThumbnail> { thumbnail, _, _ ->
                Fetcher {
                    thumbnails += thumbnail.picture.path
                    thumbnailsWait?.await()
                    picture
                }
            }
        val pictureFetcher =
            Fetcher.Factory<DrawerImage> { image, _, _ ->
                Fetcher {
                    whole += image.path
                    gate(image.path).await()
                    picture
                }
            }
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context)
                .components {
                    add(thumbnailFetcher)
                    add(pictureFetcher)
                }
                .build()
        )
    }

    @After fun tearDown() = SingletonImageLoader.reset()

    private fun gate(path: String) = gates.computeIfAbsent(path) { CompletableDeferred() }

    private fun show(start: Int) {
        val pictures = (1..5).map { Entry("$it.jpg", "/$it.jpg", false, size = 10, modified = 1) }
        val state = PicturesUiState(pictures, start, "NAS › Photos", loading = false)
        compose.setContent { TansuTheme { PictureScreen(state, "nas", onBack = {}) } }
    }

    private fun swipeOn() = compose.onRoot().performTouchInput { swipeLeft() }

    private fun swipeBack() = compose.onRoot().performTouchInput { swipeRight() }

    /** Waits for [asked] to be these, then sees that nothing more is asked for. */
    private fun assertAsked(asked: List<String>, vararg paths: String) {
        compose.waitUntil(timeoutMillis = 5_000) { asked.size >= paths.size }
        compose.waitForIdle()
        assertEquals(paths.toList().sorted(), asked.sorted())
    }

    @Test
    fun `the pictures on either side come down once the one on show has`() {
        show(start = 2)
        assertAsked(thumbnails, "/2.jpg", "/3.jpg", "/4.jpg")
        assertAsked(whole, "/3.jpg")

        gate("/3.jpg").complete(Unit)
        assertAsked(whole, "/2.jpg", "/3.jpg", "/4.jpg")

        // The next one's already on its way, and the one after waits for it.
        swipeOn()
        compose.onNodeWithText("4 of 5").assertIsDisplayed()
        assertAsked(whole, "/2.jpg", "/3.jpg", "/4.jpg")
        gate("/4.jpg").complete(Unit)
        assertAsked(whole, "/2.jpg", "/3.jpg", "/4.jpg", "/5.jpg")
    }

    @Test
    fun `a picture lets its thumbnail go first, but not for long`() {
        thumbnailsWait = CompletableDeferred()
        compose.mainClock.autoAdvance = false
        show(start = 0)
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        assertAsked(thumbnails, "/1.jpg", "/2.jpg")
        assertAsked(whole)

        compose.mainClock.advanceTimeBy(200)
        assertAsked(whole, "/1.jpg")
    }

    @Test
    fun `a picture that can't be had says so, holds up no other, and is tried again`() {
        show(start = 0)
        assertAsked(whole, "/1.jpg")
        gate("/1.jpg").completeExceptionally(IOException("The server's gone"))
        assertAsked(whole, "/1.jpg", "/2.jpg")
        compose.onNodeWithText("This picture can't be shown", substring = true).assertIsDisplayed()

        gates["/1.jpg"] = CompletableDeferred(Unit)
        gate("/2.jpg").complete(Unit)
        swipeOn()
        assertAsked(whole, "/1.jpg", "/2.jpg", "/3.jpg")
        swipeBack()
        assertAsked(whole, "/1.jpg", "/1.jpg", "/2.jpg", "/3.jpg")
        compose.onNodeWithText("This picture can't be shown", substring = true).assertDoesNotExist()
    }
}
