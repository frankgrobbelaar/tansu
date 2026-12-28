package io.github.frankgrobbelaar.tansu.ui.viewer

import android.webkit.MimeTypeMap
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.Fetcher as Copies
import io.github.frankgrobbelaar.tansu.files.nameOf
import java.io.File
import kotlinx.coroutines.flow.StateFlow
import okio.Path.Companion.toOkioPath

/**
 * A picture in a drawer, as Coil loads it: the phone's own file, or the copy of a server's that's
 * fetched to the phone and kept. Its size and date tell a changed file apart.
 */
data class DrawerImage(val drawerId: String, val path: String, val size: Long, val modified: Long) {
    constructor(
        drawerId: String,
        entry: Entry,
    ) : this(drawerId, entry.path, entry.size, entry.modified)

    internal val entry: Entry
        get() = Entry(nameOf(path), path, isFolder = false, size = size, modified = modified)
}

/**
 * Coil, able to load [DrawerImage]s and their [DrawerThumbnail]s from the [drawers], with [copies]
 * for servers' pictures, and their thumbnails kept in the cache folder.
 */
fun drawerImageLoader(
    context: PlatformContext,
    drawers: StateFlow<List<Drawer>>,
    copies: Copies,
): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            add(DrawerImageFetcher.Factory(drawers, copies))
            add(DrawerImageKeyer)
            add(DrawerThumbnailFetcher.Factory(drawers, File(context.cacheDir, THUMBNAIL_SCRATCH)))
            add(DrawerThumbnailKeyer)
        }
        .diskCache {
            DiskCache.Builder()
                .directory(File(context.cacheDir, THUMBNAILS))
                .maxSizeBytes(THUMBNAILS_MAX_BYTES)
                .build()
        }
        .build()

/** The cache folder thumbnails are kept in. */
private const val THUMBNAILS = "thumbnails"

/** Room for the thumbnails of some 6,000 photos, at about 40 KB each. */
private const val THUMBNAILS_MAX_BYTES = 256L * 1024 * 1024

/** The cache folder a server's picture comes down to while its thumbnail is made. */
internal const val THUMBNAIL_SCRATCH = "thumbnailing"

private class DrawerImageFetcher(
    private val image: DrawerImage,
    private val drawer: Drawer,
    private val copies: Copies,
    private val options: Options,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val extension = image.path.substringAfterLast('.', "").lowercase()
        val onPhone = drawer.kind == Drawer.Kind.Phone
        val file =
            if (onPhone) File(image.path) else copies.fetch(drawer, listOf(image.entry)).single()
        return SourceFetchResult(
            source = ImageSource(file.toOkioPath(), options.fileSystem),
            mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension),
            dataSource = if (onPhone) DataSource.DISK else DataSource.NETWORK,
        )
    }

    class Factory(private val drawers: StateFlow<List<Drawer>>, private val copies: Copies) :
        Fetcher.Factory<DrawerImage> {
        override fun create(
            data: DrawerImage,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher? =
            drawers.value
                .find { it.id == data.drawerId }
                ?.let { DrawerImageFetcher(data, it, copies, options) }
    }
}

/** Remembered by drawer, path, size and date, so a changed picture loads again. */
private object DrawerImageKeyer : Keyer<DrawerImage> {
    override fun key(data: DrawerImage, options: Options) =
        "${data.drawerId}:${data.path}:${data.size}:${data.modified}"
}
