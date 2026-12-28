package io.github.frankgrobbelaar.tansu.files

import io.github.frankgrobbelaar.tansu.servers.Secret
import io.github.frankgrobbelaar.tansu.servers.Secrets
import io.github.frankgrobbelaar.tansu.servers.Server
import java.security.Security
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assume.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName

/**
 * A real Samba server in Docker, which shares its /media as Media with sam, whose password is oak.
 * [options] are more lines for the share, which the image takes from 4.23 on. CI always has Docker;
 * without it, as on a laptop that hasn't got it, the tests that need a server are skipped.
 */
internal class SambaServer(
    version: String = "4.23.15",
    wideLinks: Boolean = true,
    options: List<String> = emptyList(),
) : AutoCloseable {
    private val container: GenericContainer<*>

    val host: String
        get() = container.host

    val port: Int
        get() = container.getMappedPort(PORT)

    init {
        // As tansu does when it starts: Android signs messages itself, and the system here can't
        // without it.
        Security.addProvider(BouncyCastleProvider())
        // CI always has Docker: without it there, these fail rather than quietly not run.
        assumeTrue(
            "Docker isn't available, so the Samba tests are skipped",
            System.getenv("CI") != null || DockerClientFactory.instance().isDockerAvailable,
        )
        container =
            GenericContainer(DockerImageName.parse("crazymax/samba:$version"))
                .withExposedPorts(PORT)
                .withEnv("SAMBA_WIDE_LINKS", if (wideLinks) "yes" else "no")
                .withCopyToContainer(Transferable.of(configWith(options)), "/data/config.yml")
                .waitingFor(Wait.forListeningPort())
        container.start()
    }

    /** Has the server itself run [script] in what it shares, and gives what that prints. */
    fun run(script: String): String {
        val ran = container.execInContainer("sh", "-c", "mkdir -p /media && cd /media && $script")
        check(ran.exitCode == 0) { "$script: ${ran.stderr}" }
        return ran.stdout
    }

    fun connect(share: String = "Media", password: String = "oak") =
        SmbFileSystem(
            Server(
                id = "nas",
                name = "NAS",
                kind = Server.Kind.Smb,
                host = host,
                port = port,
                share = share,
                username = "sam",
            ),
            OneSecret(Secret(password = password)),
        )

    override fun close() = container.stop()

    private class OneSecret(val secret: Secret) : Secrets {
        override suspend fun read(serverId: String) = secret

        override suspend fun write(serverId: String, secret: Secret) = Unit

        override suspend fun forget(serverId: String) = Unit
    }

    private companion object {
        const val PORT = 445

        fun configWith(options: List<String>) =
            """
            auth:
              - {user: sam, group: sam, uid: 1000, gid: 1000, password: oak}
            share:
              - name: Media
                path: /media
                readonly: no
                guestok: no
                validusers: sam
                options: [${options.joinToString { "\"$it\"" }}]
            """
                .trimIndent()
    }
}
