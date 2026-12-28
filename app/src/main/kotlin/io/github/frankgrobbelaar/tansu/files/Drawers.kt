package io.github.frankgrobbelaar.tansu.files

import io.github.frankgrobbelaar.tansu.servers.Server
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The drawer called [id], after a moment's wait if it isn't there: servers come after the phone
 * when tansu starts. Null for one that's been removed.
 */
suspend fun StateFlow<List<Drawer>>.whenThere(id: String): Drawer? =
    withTimeoutOrNull(WAIT_MILLIS) { mapNotNull { all -> all.find { it.id == id } }.first() }

private const val WAIT_MILLIS = 5_000L

/**
 * Every drawer: the phone, then each server in the order it was added. A server keeps its drawer,
 * with its file system and so its connections, until the server is edited or removed.
 */
class Drawers(
    private val phone: Drawer,
    servers: Flow<List<Server>>,
    private val fileSystemFor: (Server) -> FileSystem,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val open = mutableMapOf<String, Drawer>()

    val all: StateFlow<List<Drawer>> =
        servers
            .map { list ->
                closeAllBut(list)
                listOf(phone) + list.map(::drawerOf)
            }
            .stateIn(scope, SharingStarted.Eagerly, listOf(phone))

    private fun drawerOf(server: Server): Drawer {
        open[server.id]?.let { current ->
            // Its key's algorithm is filled in from the very connection that's open, which goes on.
            if (current.server?.copy(hostKeyAlgorithm = server.hostKeyAlgorithm) == server) {
                return current
            }
            closeLater(current.fileSystem)
        }
        val kind = if (server.kind == Server.Kind.Smb) Drawer.Kind.Smb else Drawer.Kind.Sftp
        return Drawer(server.id, server.name, kind, server.root, fileSystemFor(server), server)
            .also { open[server.id] = it }
    }

    private fun closeAllBut(servers: List<Server>) {
        val kept = servers.map { it.id }.toSet()
        open.keys
            .filterNot { it in kept }
            .forEach { id -> open.remove(id)?.let { closeLater(it.fileSystem) } }
    }

    /** Hangs up in the background: saying goodbye to a server is network work. */
    private fun closeLater(files: FileSystem) {
        val closeable = files as? Closeable ?: return
        scope.launch(io) {
            try {
                closeable.close()
            } catch (_: IOException) {
                // A connection that's already gone is closed enough.
            }
        }
    }
}
