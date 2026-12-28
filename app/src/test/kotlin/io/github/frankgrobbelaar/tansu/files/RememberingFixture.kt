package io.github.frankgrobbelaar.tansu.files

import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher

/** A drawer with a memory, over a disk that dates what changes. */
@OptIn(ExperimentalCoroutinesApi::class)
open class RememberingFixture {
    protected var now = ZonedDateTime.of(2026, 12, 28, 9, 0, 0, 0, ZoneOffset.UTC)
    protected val disk = MemoryFileSystem(clock = ::millis)

    protected fun TestScope.remembering(
        reach: Int = RememberingFileSystem.SERVER_REACH,
        files: FileSystem = disk,
        transfers: FileSystem? = null,
    ) =
        RememberingFileSystem(
            files,
            reach,
            UnconfinedTestDispatcher(testScheduler),
            { now },
            transfers,
        )

    protected fun millis() = now.toInstant().toEpochMilli()

    protected fun daysAgo(days: Long) = now.minusDays(days).toInstant().toEpochMilli()

    protected fun List<Entry>.names() = map { it.name }

    /** Opens the folder at [path] and looks into those in it, as Browse does: its rows, by name. */
    protected suspend fun RememberingFileSystem.lookedInto(path: String): Map<String, Entry> {
        val entries = open(path)
        lookAhead(flowOf(entries.filter { it.isOwnFolder })).collect()
        return filledIn(entries).associateBy { it.name }
    }

    protected suspend fun failureOf(call: suspend () -> Unit): FileSystemException? =
        try {
            call()
            null
        } catch (e: FileSystemException) {
            e
        }
}
