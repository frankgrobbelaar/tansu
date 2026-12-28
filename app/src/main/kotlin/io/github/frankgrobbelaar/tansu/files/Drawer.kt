package io.github.frankgrobbelaar.tansu.files

import io.github.frankgrobbelaar.tansu.servers.Server

/** A place files live, shown as a chip at the top of Browse: the phone, or a server. */
data class Drawer(
    val id: String,
    val name: String,
    val kind: Kind,
    /** Where Browse starts in this drawer, and the highest it goes. */
    val root: String,
    val fileSystem: FileSystem,
    /** The server behind this drawer; none for the phone. */
    val server: Server? = null,
) {
    /** How its files are addressed outside tansu, such as smb://nas/Media; nothing on the phone. */
    val address: String
        get() {
            val server = server ?: return ""
            val port = if (server.port != server.kind.defaultPort) ":${server.port}" else ""
            return when (server.kind) {
                Server.Kind.Smb -> "smb://${server.host}$port/${server.share}"
                Server.Kind.Sftp -> "sftp://${server.host}$port"
            }
        }

    enum class Kind {
        Phone,
        Smb,
        Sftp,
    }
}
