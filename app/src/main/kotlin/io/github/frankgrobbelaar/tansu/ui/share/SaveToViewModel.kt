package io.github.frankgrobbelaar.tansu.ui.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.frankgrobbelaar.tansu.StorageAccess
import io.github.frankgrobbelaar.tansu.TansuApplication
import io.github.frankgrobbelaar.tansu.TansuSettings
import io.github.frankgrobbelaar.tansu.files.BrowseOrder
import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.FileSystem
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.RememberingFileSystem
import io.github.frankgrobbelaar.tansu.files.byOwnDates
import io.github.frankgrobbelaar.tansu.files.foldersAhead
import io.github.frankgrobbelaar.tansu.files.isWithin
import io.github.frankgrobbelaar.tansu.files.join
import io.github.frankgrobbelaar.tansu.files.open
import io.github.frankgrobbelaar.tansu.jobs.Jobs
import io.github.frankgrobbelaar.tansu.jobs.Where
import io.github.frankgrobbelaar.tansu.ui.kit.Crumb
import io.github.frankgrobbelaar.tansu.ui.kit.DrawerTab
import io.github.frankgrobbelaar.tansu.ui.kit.Sight
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Save to: what was shared, and the drawer and folder it's going into. */
data class SaveToUiState(
    val picks: List<Entry> = emptyList(),
    /** The app the files came from, if Android says. */
    val from: String,
    val drawers: List<DrawerTab>,
    val drawer: DrawerTab,
    val crumbs: List<Crumb>,
    val folders: List<Entry> = emptyList(),
    /** Whether [folders] are the ones there, if only as they were when last listed. */
    val listed: Boolean = false,
    val loading: Boolean = true,
    /** The folder can't be listed: no All files access, or the server can't be reached. */
    val unreachable: Boolean = false,
    /** The job started, by its id: the screen can go. */
    val savedAs: Long? = null,
) {
    val bytes: Long
        get() = picks.sumOf { it.size }

    val folderName: String
        get() = crumbs.last().name

    /** The folder on show, by its path. */
    val folder: String
        get() = crumbs.last().path

    val ready: Boolean
        get() = picks.isNotEmpty() && !loading && !unreachable && savedAs == null
}

/** What Save to lets you do. */
class SaveToActions(
    val onClose: () -> Unit,
    val onSelectDrawer: (String) -> Unit,
    val onOpen: (Entry) -> Unit,
    val onCrumb: (Crumb) -> Unit,
    val onNewFolder: (String) -> Unit,
    val onSave: () -> Unit,
    /** What's in sight, as that changes. */
    val onSee: (Sight) -> Unit,
)

/** Picks a drawer and folder for files shared with tansu, then saves them there as a job. */
class SaveToViewModel(
    private val drawers: StateFlow<List<Drawer>>,
    private val access: StorageAccess,
    private val jobs: Jobs,
    private val settings: TansuSettings,
    private val shared: FileSystem,
    private val read: suspend () -> List<Entry>,
    from: String,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private var drawer = drawers.value.first()
    private var path = drawer.root
    private val _state =
        MutableStateFlow(
            SaveToUiState(
                from = from,
                drawers = drawers.value.map(::tabOf),
                drawer = tabOf(drawer),
                crumbs = crumbsOf(drawer, path),
            )
        )
    val state: StateFlow<SaveToUiState> = _state.asStateFlow()
    private val inSight = MutableStateFlow(0..0)
    private var showing: Job? = null

    init {
        viewModelScope.launch {
            val picks = read()
            _state.update { it.copy(picks = picks) }
            // Start where the last share was saved, if that drawer is still here.
            settings.lastSave.first()?.let { (drawerId, folder) ->
                drawers.value
                    .find { it.id == drawerId }
                    ?.let { last ->
                        drawer = last
                        path = folder.takeIf { it.isWithin(last.root) } ?: last.root
                    }
            }
            show()
        }
    }

    fun select(drawerId: String) {
        drawer = drawers.value.find { it.id == drawerId } ?: return
        path = drawer.root
        show()
    }

    fun open(folder: Entry) {
        path = folder.path
        show()
    }

    fun jumpTo(crumb: Crumb) {
        path = crumb.path
        show()
    }

    fun createFolder(name: String) {
        viewModelScope.launch {
            try {
                drawer.fileSystem.createFolder(join(path, name))
                path = join(path, name)
            } catch (_: FileSystemException) {
                // It stays where it was; the listing says what's there.
            }
            show()
        }
    }

    /** What's in sight: those folders are looked into first. */
    fun see(sight: Sight) {
        inSight.value = sight.rows
    }

    /** Starts copying the shared files into the folder on show, and remembers it for next time. */
    fun save() {
        val picks = _state.value.picks
        // Once is enough: a second tap would save them all again.
        if (picks.isEmpty() || _state.value.savedAs != null) return
        val crumbs = crumbsOf(drawer, path)
        val from = Where(SHARED + System.nanoTime(), "", _state.value.from, _state.value.from)
        val to = Where(drawer.id, path, drawer.name, crumbs.joinToString(" › ") { it.name })
        val id = jobs.copyIn(shared, picks, from, to)
        viewModelScope.launch { settings.rememberSave(drawer.id, path) }
        _state.update { it.copy(savedAs = id) }
    }

    /** Lists the folder picked, showing what it held last time meanwhile, then looks into it. */
    private fun show() {
        val drawer = drawer
        val path = path
        val memory = drawer.fileSystem as? RememberingFileSystem
        showing?.cancel()
        // Nothing's saved from here on till it's known the folder is there.
        _state.update { it.copy(loading = true) }
        showing = viewModelScope.launch {
            val showHidden = settings.showHidden.first()
            suspend fun folders(entries: List<Entry>) =
                withContext(compute) {
                    entries
                        .filter { it.isFolder && (showHidden || !it.isHidden) }
                        .sortedWith(BrowseOrder)
                }

            val last = memory?.remembered(path)?.let { folders(it) }
            _state.update {
                it.copy(
                    drawers = drawers.value.map(::tabOf),
                    drawer = tabOf(drawer),
                    crumbs = crumbsOf(drawer, path),
                    folders = last.orEmpty(),
                    listed = last != null,
                    loading = true,
                    unreachable = false,
                )
            }
            val now = list(drawer, path)?.let { folders(it) }
            // smbj and sshj can't be stopped: a listing moved on from must not land on this one.
            ensureActive()
            _state.update {
                it.copy(
                    folders = now.orEmpty(),
                    listed = now != null,
                    loading = false,
                    unreachable = now == null,
                )
            }
            if (now != null && memory != null) lookInto(memory)
        }
    }

    /** What's in the folder at [path], or nothing if it can't be listed. */
    private suspend fun list(drawer: Drawer, path: String): List<Entry>? =
        if (drawer.kind == Drawer.Kind.Phone && !access.granted()) {
            null
        } else {
            try {
                drawer.fileSystem.open(path)
            } catch (_: FileSystemException) {
                null
            }
        }

    /** Looks into the folders on show, so they open at once, and for what their rows say. */
    private suspend fun lookInto(memory: RememberingFileSystem) {
        val shown = _state.map { it.folders }
        try {
            memory.lookAhead(combine(shown, inSight, ::foldersAhead)).collect {
                _state.update { it.copy(folders = memory.filledIn(it.folders)) }
            }
        } catch (_: FileSystemException) {
            // The server's gone quiet, and saving there says so if it stays that way.
            _state.update { it.copy(folders = memory.filledIn(it.folders).byOwnDates()) }
        }
    }

    companion object {
        private const val SHARED = "shared-"

        fun factory(
            shared: FileSystem,
            read: suspend () -> List<Entry>,
            from: String,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = (this[APPLICATION_KEY] as TansuApplication).container
                SaveToViewModel(
                    drawers = container.drawers.all,
                    access = container.storageAccess,
                    jobs = container.jobs,
                    settings = container.settings,
                    shared = shared,
                    read = read,
                    from = from,
                )
            }
        }
    }
}

private fun tabOf(drawer: Drawer) = DrawerTab(drawer.id, drawer.name, drawer.kind)

private fun crumbsOf(drawer: Drawer, path: String): List<Crumb> {
    val names = path.removePrefix(drawer.root).split('/').filter { it.isNotEmpty() }
    val paths = names.runningFold(drawer.root, ::join).drop(1)
    return listOf(Crumb(drawer.name, drawer.root)) + names.zip(paths, ::Crumb)
}
