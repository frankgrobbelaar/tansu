package io.github.frankgrobbelaar.tansu.files

import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Makes [sockets]' sockets send what they're given at once. Left alone, TCP holds a small piece
 * back until the last one sent has been acknowledged, a whole trip to the server and back, so
 * requests meant to overlap would go out a trip apart. Neither sshj nor smbj turns that off.
 */
internal class PromptSockets(private val sockets: SocketFactory) : SocketFactory() {
    override fun createSocket(): Socket = prompt(sockets.createSocket())

    override fun createSocket(host: String?, port: Int): Socket =
        prompt(sockets.createSocket(host, port))

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        prompt(sockets.createSocket(host, port))

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = prompt(sockets.createSocket(host, port, localHost, localPort))

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = prompt(sockets.createSocket(address, port, localAddress, localPort))

    private fun prompt(socket: Socket): Socket = socket.apply { tcpNoDelay = true }
}
