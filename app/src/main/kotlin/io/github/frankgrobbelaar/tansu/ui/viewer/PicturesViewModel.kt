package io.github.frankgrobbelaar.tansu.ui.viewer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.frankgrobbelaar.tansu.TansuApplication
import io.github.frankgrobbelaar.tansu.TansuSettings
import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.Fetcher
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.RememberingFileSystem
import io.github.frankgrobbelaar.tansu.files.browseOrder
import io.github.frankgrobbelaar.tansu.files.join
import io.github.frankgrobbelaar.tansu.files.open
import io.github.frankgrobbelaar.tansu.files.renameOnce
import io.github.frankgrobbelaar.tansu.files.whenThere
import io.github.frankgrobbelaar.tansu.jobs.Job
import io.github.frankgrobbelaar.tansu.jobs.Jobs
import io.github.frankgrobbelaar.tansu.jobs.Where
import io.github.frankgrobbelaar.tansu.jobs.reasonOf
import io.github.frankgrobbelaar.tansu.ui.Notice
import io.github.frankgrobbelaar.tansu.ui.Notices
import io.github.frankgrobbelaar.tansu.ui.fetch.FetchState
import io.github.frankgrobbelaar.tansu.ui.fetch.Fetches
import io.github.frankgrobbelaar.tansu.ui.fetch.Purpose
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The pictures in a folder, in Browse's order, the one to start at, and what's being done here. */
data class PicturesUiState(
    val pictures: List<Entry> = emptyList(),
    val start: Int = 0,
    /** Where they are, such as "NAS › Media › Photos". */
    val label: String = "",
    val loading: Boolean = true,
    /** The folder couldn't be listed. */
    val failed: Boolean = false,
    /** Every one of them has been deleted from here: there's nothing left to show. */
    val emptied: Boolean = false,
    /** The paths of those being renamed, which are left alone until that's through. */
    val renaming: Set<String> = emptySet(),
    /** The name of the drawer they're in, and whether it's a server's. */
    val drawer: String = "",
    val onServer: Boolean = false,
    /** How the drawer's files are addressed outside tansu, such as smb://nas/Media. */
    val address: String = "",
    /** The download or delete started here that's running, or waiting its turn. */
    val job: Job? = null,
    /** A picture on its way to the phone, or there, for another app. */
    val fetches: FetchState = FetchState(),
    /** Something to say once, such as where a download went. */
    val notice: Notice? = null,
)

/** A folder's pictures, as they were last listed, to swipe through and do things with. */
class PicturesViewModel(
    private val drawers: StateFlow<List<Drawer>>,
    private val settings: TansuSettings,
    private val jobs: Jobs,
    private val notices: Notices,
    fetcher: Fetcher,
    private val key: Viewer.Picture,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    /** The drawer they're in, once it's there. */
    private var drawer: Drawer? = null
    private val folder = MutableStateFlow(PicturesUiState())
    private val started = MutableStateFlow(Started())
    private val fetches = Fetches(fetcher, viewModelScope, notices::refuse)

    val state: StateFlow<PicturesUiState> =
        combine(folder, started, jobs.all, fetches.state, notices.next) {
                folder,
                started,
                all,
                fetches,
                notice ->
                val going = started.deleting.values.toSet()
                val left = folder.pictures.filterNot { it.path in going }
                folder.copy(
                    pictures = left,
                    emptied = left.isEmpty() && folder.pictures.isNotEmpty(),
                    job = all.firstOrNull { it.active && it.id in started.ids },
                    fetches = fetches,
                    notice = notice,
                )
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, folder.value)

    init {
        viewModelScope.launch {
            val drawer = drawers.whenThere(key.drawerId)
            this@PicturesViewModel.drawer = drawer
            folder.value =
                if (drawer == null) PicturesUiState(loading = false, failed = true)
                else picturesIn(drawer)
        }
        viewModelScope.launch {
            // One that couldn't be deleted, or whose delete was cancelled, is still there.
            combine(started, jobs.all) { started, all -> started.keptBy(all) }
                .filter { it.isNotEmpty() }
                .collect { kept -> started.update { it.copy(deleting = it.deleting - kept) } }
        }
    }

    private suspend fun picturesIn(drawer: Drawer): PicturesUiState {
        val choices = settings.choices.first()
        val here =
            PicturesUiState(
                label = labelOf(drawer, key.folder),
                loading = false,
                drawer = drawer.name,
                onServer = drawer.kind != Drawer.Kind.Phone,
                address = drawer.address,
            )
        return try {
            val listed = remembered(drawer) ?: drawer.fileSystem.open(key.folder)
            val pictures =
                withContext(compute) {
                    listed
                        .filter { viewingOf(it) == Viewing.Picture }
                        .filter { choices.showHidden || !it.isHidden }
                        .sortedWith(browseOrder(choices.sort))
                }
            val start = pictures.indexOfFirst { it.path == key.path }.coerceAtLeast(0)
            here.copy(pictures = pictures, start = start)
        } catch (_: FileSystemException) {
            here.copy(failed = true)
        }
    }

    /** What Browse has just listed, unless the picture to start at isn't in it. */
    private fun remembered(drawer: Drawer): List<Entry>? =
        (drawer.fileSystem as? RememberingFileSystem)?.remembered(key.folder)?.takeIf { entries ->
            entries.any { it.path == key.path }
        }

    /** Fetches [picture] from its server to the phone, for another app to open or share. */
    fun fetch(picture: Entry, purpose: Purpose) {
        drawer?.let { fetches.fetch(it, listOf(picture), purpose) }
    }

    fun cancelFetch() = fetches.cancel()

    fun fetchedHandled() = fetches.handled()

    /**
     * Copies [picture] from its server into the phone's Download folder, beside anything there that
     * has its name.
     */
    fun download(picture: Entry) {
        val phone = drawers.value.first()
        val to = join(phone.root, DOWNLOADS)
        change(phone) {
            if (phone.fileSystem.stat(to) == null) phone.fileSystem.createFolder(to)
            val id = jobs.download(picture, here(), phone.at(to))
            started.update { it.copy(ids = it.ids + id) }
        }
    }

    /** Deletes [picture] for good, and goes on to the next one at once. */
    fun delete(picture: Entry) {
        val id = jobs.delete(listOf(picture), here())
        started.update { Started(it.ids + id, it.deleting + (id to picture.path)) }
    }

    /** Renames [picture] to [name], where it is. The extension is the caller's to keep. */
    fun rename(picture: Entry, name: String) {
        val drawer = drawer ?: return
        val renamed = picture.copy(name = name, path = join(key.folder, name))
        folder.update { it.copy(renaming = it.renaming + picture.path) }
        change(drawer) {
            try {
                drawer.fileSystem.renameOnce(picture.path, renamed.path)
                // The name may be that of one deleted from here before: it's this one's now.
                started.update { it.without(renamed.path) }
                folder.update { folder ->
                    val others = folder.pictures.filterNot { it.path == renamed.path }
                    folder.copy(
                        pictures = others.map { if (it.path == picture.path) renamed else it }
                    )
                }
            } finally {
                folder.update { it.copy(renaming = it.renaming - picture.path) }
            }
        }
    }

    fun noticeShown(notice: Notice) = notices.said(notice)

    /**
     * Does [block] to [drawer], and sees it through though the user goes back meanwhile; a refusal
     * is said once, on whichever screen that is.
     */
    private fun change(drawer: Drawer, block: suspend () -> Unit) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    block()
                } catch (e: FileSystemException) {
                    notices.refuse(Notice.Refused(reasonOf(e), drawer.name))
                }
            }
        }
    }

    private fun here(): Where =
        checkNotNull(drawer) { "Pictures come from a drawer" }.at(key.folder)

    private fun Drawer.at(folder: String) = Where(id, folder, name, labelOf(this, folder))

    /** The jobs started here, and the path of the picture each delete among them takes. */
    private data class Started(
        val ids: Set<Long> = emptySet(),
        val deleting: Map<Long, String> = emptyMap(),
    ) {
        /** As it is once what was deleted at [path] doesn't matter any more. */
        fun without(path: String) = copy(deleting = deleting.filterValues { it != path })

        /** The deletes that left their picture where it was, by what [all] the jobs say. */
        fun keptBy(all: List<Job>): Set<Long> =
            all.filter { it.status == Job.Status.Cancelled || it.failures.isNotEmpty() }
                .map { it.id }
                .filter { it in deleting }
                .toSet()
    }

    companion object {
        /** Android's own name for it on every phone, whatever its language. */
        private const val DOWNLOADS = "Download"

        fun factory(key: Viewer.Picture): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = (this[APPLICATION_KEY] as TansuApplication).container
                PicturesViewModel(
                    drawers = container.drawers.all,
                    settings = container.settings,
                    jobs = container.jobs,
                    notices = container.notices,
                    fetcher = container.fetcher,
                    key = key,
                )
            }
        }
    }
}

/** A folder as a person reads it: the drawer, then each folder down from its top. */
internal fun labelOf(drawer: Drawer, folder: String): String =
    (listOf(drawer.name) + folder.removePrefix(drawer.root).split('/').filter { it.isNotEmpty() })
        .joinToString(" › ")
