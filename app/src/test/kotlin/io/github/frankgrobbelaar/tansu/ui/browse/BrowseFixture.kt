package io.github.frankgrobbelaar.tansu.ui.browse

import androidx.lifecycle.SavedStateHandle
import io.github.frankgrobbelaar.tansu.MainDispatcherRule
import io.github.frankgrobbelaar.tansu.MemoryStore
import io.github.frankgrobbelaar.tansu.TansuSettings
import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.file
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.folder
import io.github.frankgrobbelaar.tansu.files.Fetcher
import io.github.frankgrobbelaar.tansu.files.FileSystem
import io.github.frankgrobbelaar.tansu.files.HostKey
import io.github.frankgrobbelaar.tansu.files.RememberingFileSystem
import io.github.frankgrobbelaar.tansu.jobs.Clipboard
import io.github.frankgrobbelaar.tansu.jobs.Jobs
import io.github.frankgrobbelaar.tansu.servers.SavedServers
import io.github.frankgrobbelaar.tansu.servers.Server
import io.github.frankgrobbelaar.tansu.ui.Notices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** Browse's ViewModel with a phone to browse, a NAS to add to it, and everything else it needs. */
open class BrowseFixture {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val folder = TemporaryFolder()

    protected class FakeServers : SavedServers {
        override val all = MutableStateFlow(emptyList<Server>())
        override val added = MutableSharedFlow<Server>(extraBufferCapacity = 1)
        val trusted = mutableMapOf<String, HostKey>()
        val shares = mutableMapOf<String, String>()
        val removed = mutableListOf<String>()

        override suspend fun trustKey(serverId: String, key: HostKey) {
            trusted[serverId] = key
        }

        override suspend fun useShare(serverId: String, share: String) {
            shares[serverId] = share
        }

        override suspend fun remove(serverId: String) {
            removed += serverId
        }
    }

    protected val root = "/storage/emulated/0"
    protected val download = "$root/Download"
    protected val files =
        FakeFileSystem(
            mapOf(
                root to
                    listOf(
                        file(root, "notes.txt"),
                        folder(root, "Pictures"),
                        folder(root, "Download"),
                        file(root, ".hidden"),
                    ),
                download to
                    listOf(
                        file(download, "b.pdf"),
                        folder(download, "Receipts"),
                        file(download, "a.pdf"),
                    ),
            )
        )
    protected val nasFiles = FakeFileSystem(mapOf("/" to listOf(folder("", "Films"))))
    protected val phone = Drawer("phone", "Phone", Drawer.Kind.Phone, root, files)
    protected val nasServer = Server("nas", "NAS", Server.Kind.Smb, "nas", 445, share = "Media")
    protected val nas = Drawer("nas", "NAS", Drawer.Kind.Smb, "/", nasFiles, nasServer)
    protected val drawers = MutableStateFlow(listOf(phone))
    protected val servers = FakeServers()
    protected val settings = TansuSettings(MemoryStore())
    protected val jobs =
        Jobs(drawers, CoroutineScope(SupervisorJob() + main.dispatcher), io = main.dispatcher)
    protected val notices = Notices(jobs)
    protected val clipboard = Clipboard()
    protected var granted = true

    protected fun viewModel(saved: SavedStateHandle = SavedStateHandle(), jobs: Jobs = this.jobs) =
        BrowseViewModel(
            drawers = drawers,
            access = { granted },
            servers = servers,
            settings = settings,
            jobs = jobs,
            notices = Notices(jobs),
            clipboard = clipboard,
            fetcher = Fetcher(folder.root, io = main.dispatcher),
            savedState = saved,
            compute = main.dispatcher,
        )

    /** A server's files, remembered as the app does it. */
    protected fun remembering(files: FileSystem) =
        RememberingFileSystem(files, io = main.dispatcher)
}
