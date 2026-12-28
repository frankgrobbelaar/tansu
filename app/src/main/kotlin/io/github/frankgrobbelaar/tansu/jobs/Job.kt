package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.Entry
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * One copy, move or delete: what it works on, where it puts things, and how far it got. Jobs are
 * immutable; the engine replaces a job with its next state as it runs.
 *
 * A job's [Journal] keeps all of it but how it's going (its status, progress and failures), which a
 * job brought back works out afresh.
 */
@Serializable
data class Job(
    val id: Long,
    val kind: Kind,
    /** What was picked, all from one folder of one drawer. */
    val picks: List<Entry>,
    val from: Where,
    /** Where copies and moves go; none for a delete. */
    val to: Where?,
    /** What to do about each picked name that's already in the target folder. */
    val clashes: Map<String, Clash> = emptyMap(),
    /** The files there as they were shown to be settled, by the same names. */
    val shown: Map<String, Stamp> = emptyMap(),
    @Transient val status: Status = Status.Queued,
    @Transient val progress: Progress = Progress(),
    @Transient val failures: List<Failure> = emptyList(),
    /** Source paths already done, so a resumed job carries on where it was. */
    val done: Set<String> = emptySet(),
    /**
     * Where each pick went, by its path, once its clash was settled, and any file that had to go
     * under a new name. A resumed or retried job carries on there instead of asking again.
     */
    val placed: Map<String, Placement> = emptyMap(),
    /**
     * Files a move has copied but not yet checked and removed from where they came from: the
     * source's path, and where its copy is.
     */
    val copied: Map<String, String> = emptyMap(),
    /**
     * When each file copied but not yet done last changed, as its source said right after it was
     * copied: a move removes the original only while it still says so.
     */
    val asCopied: Map<String, Long> = emptyMap(),
    /**
     * Moved folders this job has begun removing from where they were: one that's gone when the job
     * resumes went with the move.
     */
    val removing: Set<String> = emptySet(),
    /** This job's hidden file, half written when it stopped: cancelling removes it. */
    val partial: String? = null,
    /** The source path of the file in [partial], so a resumed job knows whose it is. */
    val partialOf: String? = null,
    /**
     * The file in [partial] as its source said it was when the job began writing it: the job
     * carries on with what it wrote only while the source still says so. None for a file too small
     * to be worth carrying on with.
     */
    val partialAs: Stamp? = null,
    /** Where the hidden file was being renamed to, when it stopped as it was named. */
    val landing: String? = null,
    /**
     * Every file this job named, and every folder it made, by its path in lower case: a file it
     * never replaces, and a folder that gets its original's date.
     */
    val written: Set<String> = emptySet(),
    /** Part of this job's hidden names, so no other job or phone writes into them. */
    val token: String = "",
    /** Read from another app, which only lends its files while it shares them: no retrying. */
    val outside: Boolean = false,
    /** A copy asked for as a download: where it went is what to say of it. */
    val download: Boolean = false,
    /** Picks kept under a new name because the name was taken. */
    val keptBoth: Int = 0,
    @Transient val skipped: Int = 0,
    /**
     * The files in each picked folder, by the folder's path, as this run found them: what the job's
     * detail shows inside a folder. A folder moved within a drawer goes whole, so it has none.
     */
    @Transient val inside: Map<String, List<Entry>> = emptyMap(),
    @Transient val finishedAt: Long? = null,
) {
    enum class Kind {
        Copy,
        Move,
        Delete,
    }

    sealed interface Status {
        data object Queued : Status

        data object Running : Status

        /** Paused by the user, or because [lost] stopped answering; resuming carries on. */
        data class Paused(val lost: String? = null) : Status

        data object Done : Status

        data object Cancelled : Status
    }

    /** Still to finish: queued, running or paused. */
    val active: Boolean
        get() = status !is Status.Done && status !is Status.Cancelled

    /** Finished with failures that running it again could fix. */
    val canRetry: Boolean
        get() = status == Status.Done && failures.any { it.reason.retryable } && !outside

    /** Ended early for [reason]: every pick still to go fails with it. */
    internal fun ended(at: Long, reason: Failure.Reason): Job {
        val settled = done + failures.map { it.path }
        val left = picks.filter { it.path !in settled }.map { Failure(it.name, it.path, reason) }
        return copy(status = Status.Done, finishedAt = at, failures = failures + left)
    }

    /** Every pick's bytes, as far as the picks say; folders count once they're walked. */
    val pickedBytes: Long
        get() = picks.sumOf { it.size }
}

/** A file's [size] and when it last [modified]: what tells a changed file apart. */
@Serializable
data class Stamp(val size: Long, val modified: Long) {
    constructor(file: Entry) : this(file.size, file.modified)
}

/**
 * Where something went: its [path], and whether it was to [replace] what was there, which was
 * [replacing] when the choice was settled: a file that's changed since isn't replaced.
 */
@Serializable
data class Placement(val path: String, val replace: Boolean, val replacing: Stamp? = null)

/** A folder in a drawer, with the names the UI shows for it. */
@Serializable
data class Where(
    val drawerId: String,
    val folder: String,
    val drawerName: String,
    /** The folder as a person reads it, such as "NAS › Media › Photos". */
    val label: String,
)

/** What to do when a picked name is already in the target folder. */
enum class Clash {
    /** Copy it under a new name, such as "IMG_2041 (1).jpg". The safe choice. */
    KeepBoth,
    /** Replace the file that's there; a folder is merged into the one that's there. */
    Replace,
    Skip,
}

data class Progress(
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val itemsDone: Int = 0,
    val itemsTotal: Int = 0,
    /** The file being worked on, by its name. */
    val current: String? = null,
    /** The file being worked on, by its path. */
    val currentPath: String? = null,
    val bytesPerSecond: Long = 0,
    /** Still walking folders to find out how much there is. */
    val counting: Boolean = true,
) {
    val fraction: Float
        get() =
            when {
                bytesTotal > 0 -> (bytesDone.toFloat() / bytesTotal).coerceIn(0f, 1f)
                itemsTotal > 0 -> (itemsDone.toFloat() / itemsTotal).coerceIn(0f, 1f)
                else -> 0f
            }

    /** Seconds left at the current speed, when there's a speed to go by. */
    val secondsLeft: Long?
        get() =
            if (bytesPerSecond <= 0 || bytesTotal <= 0) null
            else (bytesTotal - bytesDone).coerceAtLeast(0) / bytesPerSecond
}

/**
 * A file that didn't make it, and why: [atSource] when it was where it came from that said no, so
 * it's that drawer the words name.
 */
data class Failure(
    val name: String,
    val path: String,
    val reason: Reason,
    val atSource: Boolean = false,
) {
    enum class Reason {
        NotFound,
        AccessDenied,
        NoSpace,
        Exists,
        Unreadable,
        Unreachable,
        /** Tansu and the server have no way of connecting in common. */
        Incompatible,
        /** The server turned the login down, or the private key can't be read. */
        LoginRefused,
        /** The SMB server let the login in only as a guest: the username is likely mistyped. */
        LetInAsGuest,
        /** The server's key isn't the one trusted. */
        KeyChanged,
        /** Connecting to the server failed in a way nobody foresaw. */
        Unexpected,
        /** A folder can't be copied or moved into itself. */
        IntoItself,
        /** The copy's size didn't match, so the original was kept. */
        Mismatch,
        /** A link inside a folder points somewhere else entirely, so it's left where it is. */
        Link,
        /** One of it and another beside it is a link to the other, and nothing says which. */
        Twin,
        /** The name is longer than where it's going takes, and a file manager doesn't rename. */
        NameTooLong;

        /** Whether trying again could go differently. */
        val retryable: Boolean
            get() = this !in setOf(IntoItself, Link, Twin, NameTooLong)
    }
}
