package io.github.frankgrobbelaar.tansu.ui.fetch

import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.Fetcher
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.jobs.reasonOf
import io.github.frankgrobbelaar.tansu.ui.Notice
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What a server's files are fetched for. */
enum class Purpose {
    /** To open one in another app. */
    Open,
    /** To read a PDF in tansu. */
    Read,
    Share,
}

/** Server files on their way to the phone: the first one's name, and how far they all are. */
data class Fetching(val name: String, val bytesDone: Long, val bytesTotal: Long) {
    val fraction: Float
        get() = if (bytesTotal > 0) (bytesDone.toFloat() / bytesTotal).coerceIn(0f, 1f) else 0f
}

/** Files fetched and ready to hand over, once. */
data class Fetched(val files: List<File>, val purpose: Purpose)

/** How a screen's fetching stands: what's on its way, and what has come. */
data class FetchState(val fetching: Fetching? = null, val fetched: Fetched? = null)

/**
 * Fetches a server's files to the phone for one screen, in its [scope]: to hand to another app, or
 * to read here. One lot at a time, as it's what the user is waiting for. [onRefused] is told when
 * they can't be had.
 */
class Fetches(
    private val fetcher: Fetcher,
    private val scope: CoroutineScope,
    private val onRefused: (Notice.Refused) -> Unit,
) {
    private val fetching = MutableStateFlow<Fetching?>(null)
    private val fetched = MutableStateFlow<Fetched?>(null)
    private var underWay: Job? = null

    val state: Flow<FetchState> = combine(fetching, fetched, ::FetchState)

    /** Fetches [entries] from [drawer], in place of any still on their way. */
    fun fetch(drawer: Drawer, entries: List<Entry>, purpose: Purpose) {
        val total = entries.sumOf { it.size }
        val progress = MutableStateFlow(Fetching(entries.first().name, 0, total))
        underWay?.cancel()
        underWay = scope.launch {
            // A file kept from before is there at once: nothing flashes by to say it's coming.
            val shown = launch {
                delay(SHOWN_AFTER_MILLIS)
                try {
                    progress.collect { fetching.value = it }
                } finally {
                    fetching.value = null
                }
            }
            try {
                val got =
                    fetcher.fetch(drawer, entries) { bytes ->
                        progress.update { it.copy(bytesDone = bytes) }
                    }
                ensureActive()
                fetched.value = Fetched(got, purpose)
            } catch (e: FileSystemException) {
                ensureActive()
                onRefused(Notice.Refused(reasonOf(e), drawer.name))
            } finally {
                shown.cancel()
            }
        }
    }

    fun cancel() {
        underWay?.cancel()
        fetching.value = null
    }

    /** What came has been handed over. */
    fun handled() {
        fetched.value = null
    }

    private companion object {
        const val SHOWN_AFTER_MILLIS = 300L
    }
}
