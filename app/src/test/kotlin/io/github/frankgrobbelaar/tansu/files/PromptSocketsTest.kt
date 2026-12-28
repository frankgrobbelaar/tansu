package io.github.frankgrobbelaar.tansu.files

import java.net.InetAddress
import java.net.ServerSocket
import javax.net.SocketFactory
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSocketsTest {
    private val sockets = PromptSockets(SocketFactory.getDefault())

    @Test
    fun `a socket sends what it's given at once, whichever way it's made`() {
        val here = InetAddress.getLoopbackAddress()
        ServerSocket(0, 0, here).use { server ->
            val port = server.localPort
            val made =
                listOf(
                    sockets.createSocket(),
                    sockets.createSocket(here.hostAddress, port),
                    sockets.createSocket(here, port),
                    sockets.createSocket(here.hostAddress, port, here, 0),
                    sockets.createSocket(here, port, here, 0),
                )

            made.forEach { socket -> socket.use { assertTrue(it.tcpNoDelay) } }
        }
    }
}
