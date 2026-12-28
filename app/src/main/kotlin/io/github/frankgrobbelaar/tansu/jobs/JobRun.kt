package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.FileSystem
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.StreamRefused
import io.github.frankgrobbelaar.tansu.files.areBehindLink
import io.github.frankgrobbelaar.tansu.files.isWithin
import io.github.frankgrobbelaar.tansu.files.join
import io.github.frankgrobbelaar.tansu.files.nameOf
import io.github.frankgrobbelaar.tansu.files.parentOf
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** A drawer's file system, and whether it's across a network that can drop. */
internal class Side(val files: FileSystem, val remote: Boolean, val name: String)

/** The server named [name] stopped answering for longer than a job waits. */
internal class ConnectionLost(val name: String) : Exception("Lost $name")

/** One step of a copy or move, from [from] to [path]. */
private sealed class Step(val from: Entry, val path: String)

private class MakeFolder(from: Entry, path: String) : Step(from, path)

/**
 * [from] copied to [path]; over what's there if [replace], while it's still [replacing]; a move
 * [keep]s the original.
 */
private class CopyFile(
    from: Entry,
    path: String,
    val replace: Boolean,
    val keep: Boolean,
    val replacing: Stamp? = null,
) : Step(from, path)

private class Rename(from: Entry, path: String) : Step(from, path)

/**
 * The target folder's names, and which of them this job put there, all in lower case; and what was
 * [found] there by each name.
 */
private class Names(
    val there: MutableSet<String>,
    val ours: MutableSet<String>,
    val found: Map<String, Entry>,
) {
    /**
     * Nothing if [pick]'s name is free; otherwise what the user [chose], Keep both if they made no
     * choice. Names are told apart without case, as the phone and SMB do. A name another pick of
     * this job already took is never replaced: both are the user's. Nor is a file with itself, as
     * [ontoItself] says: that would be copying it onto itself.
     */
    fun clash(pick: Entry, chose: Clash?, ontoItself: Boolean): Clash? {
        val name = pick.name.lowercase()
        return when {
            name in ours -> Clash.KeepBoth
            name !in there -> null
            chose == null || (chose == Clash.Replace && ontoItself) -> Clash.KeepBoth
            else -> chose
        }
    }
}

/** The names of [entries], what's in [folder]. What the job [placed] there before is its own. */
private fun namesIn(folder: String, entries: List<Entry>, placed: Collection<Placement>): Names {
    val found = entries.associateBy { it.name.lowercase() }
    val ours = placed.filter { parentOf(it.path) == folder }.map { nameOf(it.path).lowercase() }
    return Names(found.keys.toMutableSet(), ours.toMutableSet(), found)
}

private const val HASH_RADIX = 36

/**
 * This job's own hidden name for [step]'s file, beside where it goes: unique to the job, the same
 * wherever the file ends up being named, and short, so a long name still fits beside it.
 */
private fun hiddenFor(step: CopyFile, token: String): String {
    val hash = Integer.toUnsignedString(step.from.path.hashCode(), HASH_RADIX)
    return join(parentOf(step.path), ".tansu-$token-$hash")
}

/**
 * One file that can't be done, for [reason]: found by the job itself, or said by where the files
 * come from ([atSource]) rather than where they go.
 */
private class FileFailed(val reason: Failure.Reason, val atSource: Boolean = false) : Exception()

/**
 * Carries out one job, step by step, handing each new state of it to [report].
 *
 * Every file is written under a hidden name of this job's own, and only takes its real name once
 * it's whole: it never writes over anything unless the user chose Replace, and a stop part-way
 * leaves nothing but that hidden file, which the job's [Job.partial] names for cancelling. Whatever
 * goes wrong with one file or folder is put against it and the job goes on.
 *
 * What the job must remember to carry on goes to [note], for its [Journal], before each step on a
 * drawer, so a job brought back after Android ends tansu is as safe as one resumed after a pause.
 *
 * [arrived] is told where each pick that was copied has come to, once: a folder's when it's
 * through, with everything in it, or when the job stops part-way into it.
 */
internal class JobRun(
    job: Job,
    source: Side,
    target: Side?,
    private val report: (Job) -> Unit,
    private val note: (List<Change>) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val arrived: (String) -> Unit = {},
) {
    /** All of the job but the sets that grow with every file, which are kept apart below. */
    private var state: Job = job
    private val notes = Notes(job, note)
    private val done = notes.done
    private val written = notes.written

    // Nothing changes on a drawer before the job has written down where it stands, so a job brought
    // back knows of every step it may have taken: the same as a pause just before that step, or
    // just after it with the answer lost.
    private val source =
        Side(source.files.before { notes.writeDown(state) }, source.remote, source.name)
    private val target = target?.let {
        Side(it.files.before { notes.writeDown(state) }, it.remote, it.name)
    }

    // A broken stream between two places on the phone is its storage, not a network to wait out.
    private val patience =
        Patience(
            local = !source.remote && target?.remote != true,
            lost = (target?.takeIf { it.remote } ?: source).name,
            clock = clock,
            wait = wait,
        )

    /** The job as it stands, for reports and for whoever stops it. */
    val job: Job
        get() = state.copy(done = done.toSet(), written = written.toSet())

    private val meter = Meter()

    suspend fun run(): Job {
        // A resumed or retried job counts again from nothing; what's done is quickly passed over.
        state =
            state.copy(
                status = Job.Status.Running,
                failures = emptyList(),
                progress = Progress(),
                skipped = 0,
            )
        report(job)
        when (state.kind) {
            Job.Kind.Delete -> delete()
            Job.Kind.Copy,
            Job.Kind.Move -> transfer()
        }
        state = state.copy(status = Job.Status.Done, finishedAt = clock())
        report(job)
        return job
    }

    // Copying and moving

    private suspend fun transfer() {
        val to = checkNotNull(state.to)
        val target = checkNotNull(target)
        val sameDrawer = state.from.drawerId == to.drawerId
        settleLeftover(target)
        val names =
            try {
                val there = retrying { target.files.list(to.folder) }
                namesIn(to.folder, there, state.placed.values)
            } catch (e: FileSystemException) {
                // The folder they were going to is gone or closed: none of them can go there.
                state.picks.filter { it.path !in done }.forEach { fail(it, reasonOf(e)) }
                dropPartial(target)
                return
            }
        val walked = mutableListOf<Entry>()
        val plans = state.picks.map { it to plan(it, to.folder, names, sameDrawer, walked) }
        val moving = plans.flatMap { (_, steps) -> steps }.filter { it is CopyFile || it is Rename }
        state =
            state.copy(
                inside =
                    plans
                        .filter { (pick, _) -> pick.isFolder }
                        .associate { (pick, steps) ->
                            pick.path to steps.filterIsInstance<CopyFile>().map { it.from }
                        }
            )
        progress {
            it.copy(
                bytesTotal = moving.sumOf { step -> step.from.size },
                itemsTotal = moving.size,
                counting = false,
            )
        }
        val blocked = mutableMapOf<String, Failure.Reason>()
        for ((pick, steps) in plans) {
            try {
                carryOut(steps, target, blocked)
            } finally {
                val copied = steps.any { it is CopyFile }
                if (copied) state.placed[pick.path]?.let { arrived(it.path) }
            }
            if (pick.isFolder && steps.isNotEmpty()) finishFolder(pick, walked)
        }
        // A half kept from before for a file this run never reached, say one gone from where it
        // was, goes: a finished job can't be cancelled to remove it.
        dropPartial(target)
    }

    /** Carries out one pick's [steps]; those in a folder that's [blocked] fail with it. */
    private suspend fun carryOut(
        steps: List<Step>,
        target: Side,
        blocked: MutableMap<String, Failure.Reason>,
    ) {
        steps.forEach { step -> perform(step, target, blocked) }
        // Whatever goes into a folder changes its date, so the folders this job made get their
        // originals' now that everything's in them, the deepest first: none that has its own still
        // holds one that says today. One it merged into keeps its own.
        steps
            .asReversed()
            .filter { it is MakeFolder && it.path.lowercase() in written }
            .forEach { retrying { target.files.keepDate(it.path, it.from.modified) } }
    }

    /**
     * A folder whose steps are through: if it was moved, its folders go, deepest first, if they're
     * empty; and with nothing failed in it, it's done, so a resumed job passes it over.
     */
    private suspend fun finishFolder(folder: Entry, walked: List<Entry>) {
        val failedIn = { path: String -> state.failures.any { it.path.isWithin(path) } }
        val moving = state.kind == Job.Kind.Move
        if (moving) {
            // Remembered first, so a job that stops as it goes knows it went with the move.
            state = state.copy(removing = state.removing + folder.path)
            walked
                .filter { it.path.isWithin(folder.path) && !failedIn(it.path) }
                .sortedByDescending { it.path.length }
                .forEach { emptied -> tryOrNull { retrying { source.files.delete(emptied.path) } } }
        }
        // A moved folder that's still there, say with something new in it, is tried again.
        val gone = !moving || there(source.files, folder.path) == false
        if (!failedIn(folder.path) && gone) notes.markDone(folder.path)
    }

    /**
     * What the last run left half done, settled before another file can take its place: a file it
     * was naming when it stopped counts as copied if the naming went through, and goes if it
     * didn't. A file it was still writing stays, for that file to carry on with.
     */
    private suspend fun settleLeftover(target: Side) {
        val hidden = state.partial ?: return
        val from = state.partialOf
        val landing = state.landing ?: return
        if (from != null && wasNamed(hidden, landing, target)) {
            notes.markWritten(landing)
            state = state.copy(copied = state.copied + (from to landing))
        } else {
            // Not being named any more before it goes, so a stop as it goes can't pass for a
            // naming.
            state = state.copy(landing = null)
            try {
                retrying { target.files.delete(hidden) }
            } catch (_: FileSystemException) {
                // Gone already, or left as a hidden file nobody sees.
            }
        }
        state = state.copy(partial = null, partialOf = null, partialAs = null, landing = null)
    }

    /**
     * Whether [hidden] took the name [landing]: it's gone, and something has that name. When that
     * can't be told, it's taken as not, so the file is copied again: never lost, at worst kept
     * twice.
     */
    private suspend fun wasNamed(hidden: String, landing: String, target: Side): Boolean =
        there(target.files, hidden) == false && there(target.files, landing) == true

    /** Whether [files] has something at [path]; null when it can't say, short of not answering. */
    private suspend fun there(files: FileSystem, path: String): Boolean? =
        try {
            retrying { files.stat(path) } != null
        } catch (_: FileSystemException) {
            null
        }

    /** The steps for one pick: none if it can't go there or is skipped. */
    private suspend fun plan(
        pick: Entry,
        folder: String,
        names: Names,
        sameDrawer: Boolean,
        walked: MutableList<Entry>,
    ): List<Step> {
        val placed = state.placed[pick.path]
        return when {
            sameDrawer && pick.isFolder && folder.isWithin(pick.path) -> {
                fail(pick, Failure.Reason.IntoItself)
                emptyList()
            }
            // Resumed or retried: back to where it was going, without asking again.
            placed != null -> stepsFor(pick, placed, sameDrawer, walked)
            else -> settle(pick, folder, names, sameDrawer, walked)
        }
    }

    /** Settles [pick]'s clash, if its name is taken, and remembers where it goes. */
    private suspend fun settle(
        pick: Entry,
        folder: String,
        names: Names,
        sameDrawer: Boolean,
        walked: MutableList<Entry>,
    ): List<Step> {
        val ontoItself = sameDrawer && join(folder, pick.name) == pick.path
        val choice = names.clash(pick, state.clashes[pick.name], ontoItself)
        if (choice == Clash.Skip) {
            state = state.copy(skipped = state.skipped + 1)
            return emptyList()
        }
        val name =
            if (choice == Clash.KeepBoth) {
                state = state.copy(keptBoth = state.keptBoth + 1)
                freeName(pick.name, pick.isFolder, names.there + names.ours)
            } else {
                pick.name
            }
        names.ours += name.lowercase()
        // The file there as the user chose to replace it: one that's changed since is kept.
        val replacing =
            names.found[name.lowercase()]
                ?.takeIf { choice == Clash.Replace && !it.isFolder }
                ?.let { state.shown[pick.name] ?: Stamp(it) }
        val placement = Placement(join(folder, name), choice == Clash.Replace, replacing)
        state = state.copy(placed = state.placed + (pick.path to placement))
        return stepsFor(pick, placement, sameDrawer, walked)
    }

    /**
     * The steps that put [pick] where [placement] says. A move within one drawer is a rename,
     * unless it's to replace what's there.
     */
    private suspend fun stepsFor(
        pick: Entry,
        placement: Placement,
        sameDrawer: Boolean,
        walked: MutableList<Entry>,
    ): List<Step> =
        when {
            pick.path in done -> emptyList()
            state.kind == Job.Kind.Move && sameDrawer && !placement.replace ->
                listOf(Rename(pick, placement.path))
            pick.isFolder -> {
                val trail = trailIn(pick) ?: return emptyList()
                // A picked link is followed for what's in it, but a move takes only the link.
                if (pick.isLink && state.kind == Job.Kind.Move) walked += pick
                walk(pick, placement.path, placement.replace, keep = pick.isLink, walked, trail)
            }
            else ->
                listOf(
                    CopyFile(pick, placement.path, placement.replace, false, placement.replacing)
                )
        }

    /**
     * [folder] and everything in it, as steps that recreate it at [path], merging into what's there
     * if [replace]. Links inside it point somewhere else entirely, maybe back up the tree, so
     * they're left where they are, and so is a folder the [trail] in it loops at. Files reached
     * through a link are [keep]t on a move.
     */
    private suspend fun walk(
        folder: Entry,
        path: String,
        replace: Boolean,
        keep: Boolean,
        walked: MutableList<Entry>,
        trail: Trail,
    ): List<Step> {
        val children = childrenOf(folder) ?: return emptyList()
        if (!keep) walked += folder
        val steps = mutableListOf<Step>(MakeFolder(folder, path))
        // Two names that differ only in case are one name on the phone and SMB: a second folder
        // goes beside the first rather than into it. A second file is kept beside when named.
        val names = children.mapTo(mutableSetOf()) { it.name.lowercase() }
        val twins = children.groupingBy { it.name.lowercase() }.eachCount().filterValues { it > 1 }
        val seen = mutableSetOf<String>()
        for (child in children) {
            val first = seen.add(child.name.lowercase())
            val own = join(path, child.name)
            val childPath =
                state.placed[child.path]?.path
                    ?: when {
                        !child.isFolder || child.name.lowercase() !in twins -> own
                        first -> remember(child, own)
                        else -> remember(child, apart(child.name, path, names))
                    }
            // Only what keeps its own name merges into or replaces what's there.
            val replaces = replace && childPath == own
            when {
                child.isLink || trail.loopsAt(child) -> fail(child, Failure.Reason.Link)
                child.isFolder ->
                    steps += walk(child, childPath, replaces, keep, walked, trail.into(child))
                else -> steps += CopyFile(child, childPath, replaces, keep)
            }
        }
        return steps
    }

    /**
     * The trail in [pick]: its id, and those of the folders it's in up to the drawer's top, so a
     * link back up to any of them isn't gone into. Only a drawer that gives folders ids is asked.
     * Null if one of those folders can't be looked at, which fails [pick]: walked without that
     * folder's id, a link back up to it would take everything in it along.
     */
    private suspend fun trailIn(pick: Entry): Trail? {
        val looks = source.files.linksLookLikeFolders
        val id = pick.id ?: return Trail(emptySet(), looks)
        val above = generateSequence(parentOf(pick.path)) { if (it == "/") null else parentOf(it) }
        return try {
            val ids = above.toList().mapNotNull { retrying { source.files.stat(it) }?.id }
            Trail(ids.toSet() + id, looks)
        } catch (e: FileSystemException) {
            fail(pick, reasonOf(e), atSource = true)
            null
        }
    }

    /**
     * What's in [folder]; null if it can't be listed, which fails it, unless this job moved it
     * already. A move doesn't go into one that only turns out a link then, as Samba's do.
     */
    private suspend fun childrenOf(folder: Entry): List<Entry>? =
        try {
            val follows = folder.isLink || state.kind != Job.Kind.Move
            retrying { source.files.list(folder.path) }
                .takeIf { follows || !it.areBehindLink }
                .also { if (it == null) fail(folder, Failure.Reason.Link) }
        } catch (e: FileSystemException) {
            if (e is FileSystemException.NotFound && folder.path in state.removing) {
                // Its last delete went through as the job stopped: it went with the move.
                notes.markDone(folder.path)
            } else {
                fail(folder, reasonOf(e), atSource = true)
            }
            null
        }

    /** Remembers where [folder] goes, so a resumed job that lists its twin first agrees. */
    private fun remember(folder: Entry, path: String): String {
        state =
            state.copy(placed = state.placed + (folder.path to Placement(path, replace = false)))
        return path
    }

    private suspend fun perform(
        step: Step,
        target: Side,
        blocked: MutableMap<String, Failure.Reason>,
    ) {
        if (step is CopyFile && step.from.path in done) {
            // Done before the job stopped: quickly passed over.
            val size = step.from.size
            progress { it.copy(bytesDone = it.bytesDone + size, itemsDone = it.itemsDone + 1) }
            return
        }
        // A folder that couldn't be made takes everything meant for it down with it.
        val stoppedBy = blocked.entries.firstOrNull { step.path.isWithin(it.key) }?.value
        if (stoppedBy != null) {
            if (step is MakeFolder) blocked[step.path] = stoppedBy else fail(step.from, stoppedBy)
            return
        }
        when (step) {
            is MakeFolder ->
                try {
                    makeFolder(step.path, target)
                } catch (e: FileSystemException) {
                    fail(step.from, reasonOf(e))
                    blocked[step.path] = reasonOf(e)
                }
            is CopyFile -> attempt(step.from) { copy(step, target) }
            is Rename ->
                attempt(step.from) {
                    try {
                        retrying { source.files.rename(step.from.path, step.path) }
                    } catch (e: FileSystemException) {
                        // Its answer was lost the first time, so the second found it moved.
                        if (!movedAlready(step, e)) throw e
                    }
                    finished(step.from, bytes = step.from.size)
                }
        }
    }

    /**
     * Whether a rename that failed with [e] had gone through already: gone from where it was and
     * where it was going. A server says Exists or NotFound to the second go, as it checks.
     */
    private suspend fun movedAlready(step: Rename, e: FileSystemException): Boolean =
        (e is FileSystemException.Exists || e is FileSystemException.NotFound) &&
            retrying { source.files.stat(step.from.path) } == null &&
            retrying { source.files.stat(step.path) } != null

    /** Makes the folder at [path], or merges into the folder that's there; a file there fails. */
    private suspend fun makeFolder(path: String, target: Side) {
        try {
            retrying { target.files.createFolder(path) }
            notes.markWritten(path)
        } catch (e: FileSystemException.Exists) {
            // Merging into a folder that's there, or one this job made before it stopped.
            if (retrying { target.files.stat(path) }?.isFolder != true) throw e
        }
    }

    private suspend fun copy(step: CopyFile, target: Side) {
        val from = step.from
        val made = state.copied[from.path]
        val path =
            made
                ?: try {
                    val before = state.progress.bytesDone
                    retrying {
                        // Said at every go, so the speed is seen to drop while a server's gone.
                        progress { it.copy(current = from.name, currentPath = from.path) }
                        place(step, target, before)
                    }
                } catch (e: FileSystemException) {
                    throw e.also { dropPartial(target) }
                } catch (e: FileFailed) {
                    throw e.also { dropPartial(target) }
                }
        if (state.kind == Job.Kind.Move && !step.keep) finishMove(from, path, target)
        // Its bytes were counted as they streamed, unless it was copied before the job stopped.
        finished(from, bytes = if (made != null) from.size else 0)
    }

    /**
     * Removes a moved file's original once its copy at [path] checks out. Remembered first, so a
     * job that stops here checks that copy rather than making another.
     */
    private suspend fun finishMove(from: Entry, path: String, target: Side) {
        state = state.copy(copied = state.copied + (from.path to path))
        // Gone already: its delete went through, though the answer didn't.
        val original = atSource { retrying { source.files.stat(from.path) } } ?: return
        checkCopy(from, original, path, target)
        try {
            atSource { retrying { source.files.delete(from.path) } }
        } catch (e: FileFailed) {
            if (e.reason != Failure.Reason.NotFound) throw e
        }
    }

    /**
     * Fails a move's file unless its copy at [path] is fit to replace [original]. An original that
     * changed since it was copied, or that is the copy itself reached another way, stays, and so
     * does the copy; so does a copy that doesn't match. A retry copies the file afresh beside it.
     */
    private suspend fun checkCopy(from: Entry, original: Entry, path: String, target: Side) {
        val copiedAt = state.asCopied[from.path]
        val changed = copiedAt != null && original.modified != copiedAt
        val short = !changed && retrying { target.files.stat(path) }?.size != original.size
        // Nothing's deleted on a guess: a copy that's not as written may be one changed on the
        // server since, by someone who meant it.
        if (changed || short) {
            state = state.copy(copied = state.copied - from.path)
            throw FileFailed(Failure.Reason.Mismatch)
        }
    }

    /** What the job half wrote goes with a file that failed. */
    private suspend fun dropPartial(target: Side) {
        val partial = state.partial
        // Not being named any more before it goes, so a stop as it goes can't pass for a naming.
        state = state.copy(landing = null)
        partial?.let { tryOrNull { target.files.delete(it) } }
        state = state.copy(partial = null, partialOf = null, partialAs = null)
    }

    /**
     * Writes [step]'s file under this job's hidden name beside where it goes, checks it's all
     * there, then gives it its name. Says where it went. The job had done [before] bytes until
     * then.
     */
    private suspend fun place(step: CopyFile, target: Side, before: Long): String {
        val hidden = hiddenFor(step, state.token)
        val landing = state.landing
        if (state.partial == hidden && landing != null) {
            // It stopped as it was being named: if the hidden file's gone, the naming happened.
            return if (target.files.stat(hidden) == null) landed(landing)
            else name(step, hidden, target)
        }
        target.files.checkFits(step.path)
        val start = carryOnFrom(step, hidden, target)
        // Known before it's opened, so a stop while it opens still knows what to remove; and the
        // file as it is now, to carry on with later only while it stays so.
        val stamp = if (start > 0) state.partialAs else stampOf(step)
        state =
            state.copy(
                partial = hidden,
                partialOf = step.from.path,
                partialAs = stamp,
                landing = null,
            )
        val wrote = stream(step.from, hidden, target, start) { moved(before + it) }
        // Whole, as far as where it came from says now: a file still being written isn't. Another
        // app's shared file may not say its size, which it gives as 0.
        val now =
            atSource { source.files.stat(step.from.path) }
                ?: throw FileFailed(Failure.Reason.Mismatch)
        val unsized = state.outside && now.size == 0L
        if (!unsized && now.size != wrote) throw FileFailed(Failure.Reason.Mismatch)
        if (start > 0) checkCarriedOn(now, hidden, wrote, target)
        target.files.keepDate(hidden, now.modified)
        state = state.copy(asCopied = state.asCopied + (step.from.path to now.modified))
        return name(step, hidden, target)
    }

    /**
     * Where to carry on writing [step]'s file: part-way into what an earlier go wrote, if its
     * source hasn't changed since, less the last stretch, which a broken connection may have left
     * with gaps; otherwise from the start. Another file's hidden half, left by a run that stopped
     * before it was through, goes, and that file starts again when its turn comes.
     */
    private suspend fun carryOnFrom(step: CopyFile, hidden: String, target: Side): Long {
        val partial = state.partial ?: return 0
        // Two paths can share a hidden name's short hash, so whose half it is is checked too.
        if (partial != hidden || state.partialOf != step.from.path) {
            // Removed before it's forgotten, so a stop in between can't leave it behind.
            tryOrNull { retrying { target.files.delete(partial) } }
            state = state.copy(partial = null, partialOf = null, partialAs = null)
            return 0
        }
        val stamp = state.partialAs ?: return 0
        val written = target.files.stat(hidden)?.size ?: return 0
        if (written <= WRITTEN_AGAIN) return 0
        // The file as it is now, not as the job found it: it may have changed while it was paused.
        val now = atSource { source.files.stat(step.from.path) } ?: return 0
        val same = now.size == stamp.size && now.modified == stamp.modified && written <= now.size
        return if (same) written - WRITTEN_AGAIN else 0
    }

    /**
     * [step]'s file as its source says it is now, for a file worth carrying on with; another app's
     * shared file isn't, as nothing tells when it changed.
     */
    private suspend fun stampOf(step: CopyFile): Stamp? =
        if (state.outside || step.from.size <= WRITTEN_AGAIN) null
        else atSource { source.files.stat(step.from.path) }?.let(::Stamp)

    /**
     * Fails a carried-on file unless it's what a straight copy would be: the source still as it was
     * when its half was begun, and nothing left past the end of what was written, as a source that
     * shrank meanwhile would leave.
     */
    private suspend fun checkCarriedOn(now: Entry, hidden: String, wrote: Long, target: Side) {
        val stamp = state.partialAs
        val same = stamp != null && now.size == stamp.size && now.modified == stamp.modified
        if (!same || target.files.stat(hidden)?.size != wrote) {
            throw FileFailed(Failure.Reason.Mismatch)
        }
    }

    /**
     * Gives the whole [hidden] file its name: over what's there only if the user chose Replace, and
     * never over a file this job put there, or over the very file a move is moving.
     */
    private suspend fun name(step: CopyFile, hidden: String, target: Side): String {
        val there = if (step.replace) target.files.stat(step.path) else null
        // A file can't take a folder's place.
        if (there?.isFolder == true) throw FileSystemException.Exists(step.path)
        // The very file a move is moving, reached another way (a link, or two drawers on one
        // disk): then what this job just wrote beside it shows up beside the original too.
        val itself = state.kind == Job.Kind.Move && there != null && besideOriginal(step, hidden)
        // A file that changed after the user chose to replace it, as a job brought back days
        // later may find, is kept: both stay.
        val asChosen = step.replacing?.let { chosen -> there?.let(::Stamp) == chosen }
        val kept = itself || asChosen == false || step.path.lowercase() in written
        val replace = there != null && !kept
        return try {
            state = state.copy(landing = step.path)
            target.files.rename(hidden, step.path, replace)
            landed(step.path)
        } catch (_: FileSystemException.Exists) {
            beside(step.from, hidden, step.path, target)
        }
    }

    /** Whether [hidden], just written where [step]'s file goes, is in the folder it came from. */
    private suspend fun besideOriginal(step: CopyFile, hidden: String): Boolean =
        atSource { source.files.stat(join(parentOf(step.from.path), nameOf(hidden))) } != null

    /**
     * Keeps both when [path] turns out to be taken after all, say by a name that differs only in
     * case or that arrived while the job was paused: [hidden] takes the first free name, which a
     * resumed job remembers.
     */
    private suspend fun beside(from: Entry, hidden: String, path: String, target: Side): String {
        val folder = parentOf(path)
        val taken = target.files.list(folder).map { it.name.lowercase() }.toSet()
        val free = join(folder, freeName(nameOf(path), isFolder = false, taken))
        // Counted as it's placed, once: a file already under a new name was counted then.
        val counted = state.placed[from.path]?.let { nameOf(it.path) != from.name } == true
        state =
            state.copy(
                landing = free,
                placed = state.placed + (from.path to Placement(free, replace = false)),
                keptBoth = if (counted) state.keptBoth else state.keptBoth + 1,
            )
        target.files.rename(hidden, free)
        return landed(free)
    }

    /** The file has its name at [path]: one this job wrote, so never one it replaces. */
    private fun landed(path: String): String {
        notes.markWritten(path)
        state = state.copy(partial = null, partialOf = null, partialAs = null, landing = null)
        return path
    }

    /**
     * Streams [from] into [path], this job's own hidden file, from [start] on: from nothing if a
     * server won't write part-way into a file. Says how much the hidden file holds now, and tells
     * [holding] with each piece.
     */
    private suspend fun stream(
        from: Entry,
        path: String,
        target: Side,
        start: Long,
        holding: (Long) -> Unit,
    ): Long {
        val carried = if (start > 0) target.files.writingFrom(path, start) else null
        if (carried == null) {
            // Where the file comes from first, so one that can't be read leaves nothing behind.
            return atSource { source.files.read(from.path) }
                .use { input ->
                    target.files.write(path, replace = true).use { pump(input, it, 0, holding) }
                }
        }
        return carried.use { output ->
            atSource { source.files.read(from.path, start) }
                .use { pump(it, output, start, holding) }
        }
    }

    /**
     * More went through, just now, which makes [bytes] of the job's. Until some does, what's done
     * stays as it was: a file that broke off doesn't seem to start again as its server's waited
     * for.
     */
    private fun moved(bytes: Long) {
        patience.moved()
        progress { it.copy(bytesDone = bytes) }
    }

    // Deleting

    private suspend fun delete() {
        val order = mutableListOf<Entry>()
        val within = mutableMapOf<String, List<Entry>>()
        val list: suspend (String) -> List<Entry> = { retrying { source.files.list(it) } }
        val failed = { entry: Entry, reason: Failure.Reason ->
            fail(entry, reason, atSource = true)
        }
        for (pick in state.picks) {
            // A link goes on its own: what it points to isn't the user's to lose here.
            val going =
                if (pick.isFolder && !pick.isLink && pick.path !in done) {
                    trailIn(pick)?.let { inside(pick, it, list, failed) }.orEmpty()
                } else {
                    listOf(pick)
                }
            if (pick.isFolder) within[pick.path] = going.filterNot { it.isFolder }
            order += going
        }
        state = state.copy(inside = within)
        progress {
            it.copy(
                bytesTotal = order.sumOf { entry -> entry.size },
                itemsTotal = order.size,
                counting = false,
            )
        }
        for (entry in order) {
            when {
                entry.path in done ->
                    progress {
                        it.copy(itemsDone = it.itemsDone + 1, bytesDone = it.bytesDone + entry.size)
                    }
                // A folder that kept something it couldn't delete fails on its own: say it once.
                entry.isFolder && state.failures.any { it.path.isWithin(entry.path) } -> Unit
                else -> {
                    progress { it.copy(current = entry.name, currentPath = entry.path) }
                    attempt(entry) {
                        try {
                            retrying { source.files.delete(entry.path) }
                        } catch (_: FileSystemException.NotFound) {
                            // Already gone, which is what deleting it was for.
                        }
                        finished(entry, bytes = entry.size)
                    }
                }
            }
        }
    }

    // Shared

    /** Runs [block] for [entry]; a failure is noted against it and the job moves on. */
    private suspend fun attempt(entry: Entry, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: FileSystemException) {
            fail(entry, reasonOf(e), atSource = state.kind == Job.Kind.Delete)
        } catch (e: FileFailed) {
            fail(entry, e.reason, e.atSource)
        }
    }

    private fun finished(entry: Entry, bytes: Long) {
        notes.markDone(entry.path)
        state =
            state.copy(copied = state.copied - entry.path, asCopied = state.asCopied - entry.path)
        progress { it.copy(itemsDone = it.itemsDone + 1, bytesDone = it.bytesDone + bytes) }
    }

    private fun fail(entry: Entry, reason: Failure.Reason, atSource: Boolean = false) {
        val failure = Failure(entry.name, entry.path, reason, atSource)
        state = state.copy(failures = state.failures + failure)
        progress { it.copy(itemsDone = it.itemsDone + 1) }
    }

    private suspend fun <T> retrying(block: suspend () -> T): T =
        patience.retrying({ state.progress.current }, block)

    private fun progress(change: (Progress) -> Progress) {
        val now = clock()
        val next = meter.timed(change(state.progress), now)
        state = state.copy(progress = next)
        if (meter.due(next, now)) report(job)
    }

    companion object {
        const val CHUNK = 256 * 1024
        /** How much of a file whose writing broke off is written again when the job carries on. */
        const val WRITTEN_AGAIN = FileSystem.UNSURE_END.toLong()
        /**
         * How many folders down from a pick a walk goes into one without an id, where links look
         * like folders: further than real folders go, and short of the 40 links Linux follows in
         * one path before giving up.
         */
        const val DEEPEST = 32
        const val RETRY_FOR_MILLIS = 30_000L
        const val RETRY_EVERY_MILLIS = 3_000L
        const val REPORT_EVERY_MILLIS = 150L
        const val SPEED_WINDOW_MILLIS = 1_000L
        const val MILLIS_PER_SECOND = 1_000L
    }
}

/** Times a job's progress: its speed over about the last second, and when it's next reported. */
private class Meter {
    private var lastReport = 0L
    private var speedFrom = 0L to 0L

    /** [progress] at [now], its speed brought up to date about once a second. */
    fun timed(progress: Progress, now: Long): Progress {
        val (since, bytesThen) = speedFrom
        if (now - since < JobRun.SPEED_WINDOW_MILLIS) return progress
        speedFrom = now to progress.bytesDone
        val speed = (progress.bytesDone - bytesThen) * JobRun.MILLIS_PER_SECOND / (now - since)
        return progress.copy(bytesPerSecond = speed.coerceAtLeast(0))
    }

    /**
     * Whether [progress] is reported at [now]: not more often than it's worth, and once all's done.
     */
    fun due(progress: Progress, now: Long): Boolean {
        val all = progress.itemsDone == progress.itemsTotal
        if (now - lastReport < JobRun.REPORT_EVERY_MILLIS && !all) return false
        lastReport = now
        return true
    }
}

/** Runs [block] against where the files come from; a refusal there is said as such. */
private suspend fun <T> atSource(block: suspend () -> T): T =
    try {
        block()
    } catch (e: FileSystemException) {
        // A server that stops answering is waited out the same on either side.
        if (e is FileSystemException.Unreachable) throw e
        throw FileFailed(reasonOf(e), atSource = true)
    }

/**
 * Fails [path] at once if its name is longer than its folder takes, as a Japanese name from a
 * Windows share can be for the phone, rather than once the whole file has come across.
 */
private suspend fun FileSystem.checkFits(path: String) {
    val limit = nameLimit(parentOf(path)) ?: return
    if (nameOf(path).toByteArray().size > limit) throw FileSystemException.NameTooLong(path)
}

/**
 * Runs [block], for what's best done but needn't be: what it leaves behind is still there to see.
 */
private inline fun tryOrNull(block: () -> Unit) {
    try {
        block()
    } catch (_: FileSystemException) {
        // Best effort.
    }
}

/**
 * Tries a step again for a while when a server stops answering: Wi-Fi drops and Tailscale
 * reconnects. After that it gives up, saying it [lost] that server. A full disk or a refusal isn't
 * waited out. The while counts from the first failure, or from when bytes last moved, so a big file
 * that breaks minutes in, or a link that drops now and then, still gets through. A [local] step's
 * broken stream is the phone's storage, which waiting won't fix.
 */
internal class Patience(
    private val local: Boolean,
    private val lost: String,
    private val clock: () -> Long,
    private val wait: suspend (Long) -> Unit,
) {
    private var movedAt = 0L

    /** Bytes went through, just now. */
    fun moved() {
        movedAt = clock()
    }

    /** Runs [block], trying again as above; [what] names what it's working on, for a refusal. */
    suspend fun <T> retrying(what: () -> String?, block: suspend () -> T): T {
        var failingSince: Long? = null
        while (true) {
            try {
                return block()
            } catch (e: FileSystemException.Unreachable) {
                failingSince = giveUpAfter(failingSince, e)
            } catch (e: StreamRefused) {
                throw e.refusal
            } catch (e: IOException) {
                // A stream that broke part-way: the network, or the phone's storage.
                if (local) throw FileSystemException.Unreadable(what() ?: "", e)
                failingSince = giveUpAfter(failingSince, e)
            }
            wait(JobRun.RETRY_EVERY_MILLIS)
        }
    }

    /** Gives up once a server has been failing for long enough; says since when it has been. */
    private fun giveUpAfter(failingSince: Long?, cause: Exception): Long {
        val since = maxOf(failingSince ?: clock(), movedAt)
        if (clock() - since >= JobRun.RETRY_FOR_MILLIS) {
            throw ConnectionLost(lost).apply { initCause(cause) }
        }
        return since
    }
}

/**
 * [name] with the first free " (n)" before its extension, such as "IMG_2041 (1).jpg". [taken] holds
 * the names in the folder, in lower case.
 */
internal fun freeName(name: String, isFolder: Boolean, taken: Set<String>): String {
    val dot = if (isFolder) -1 else name.lastIndexOf('.')
    val (base, extension) = if (dot > 0) name.take(dot) to name.drop(dot) else name to ""
    return generateSequence(1) { it + 1 }
        .map { "$base ($it)$extension" }
        .first { it.lowercase() !in taken }
}

/**
 * Everything in [folder], files before the folders that hold them, by [list]. Links aren't gone
 * into: each goes on its own. A folder the [trail] in [folder] loops at has [failed], and so has
 * one that turns out a link: deleting what's in it would empty the folder it leads to, and Samba
 * wouldn't delete the link itself, as it sees that folder isn't empty. A folder gone already
 * counts, with all it held; one that can't be listed has [failed].
 */
private suspend fun inside(
    folder: Entry,
    trail: Trail,
    list: suspend (String) -> List<Entry>,
    failed: (Entry, Failure.Reason) -> Unit,
): List<Entry> {
    val children =
        try {
            list(folder.path)
        } catch (_: FileSystemException.NotFound) {
            return listOf(folder)
        } catch (e: FileSystemException) {
            failed(folder, reasonOf(e))
            return emptyList()
        }
    if (children.areBehindLink) {
        failed(folder, Failure.Reason.Link)
        return emptyList()
    }
    val all = mutableListOf<Entry>()
    for (child in children) {
        when {
            !child.isFolder || child.isLink -> all += child
            trail.loopsAt(child) -> failed(child, Failure.Reason.Link)
            else -> all += inside(child, trail.into(child), list, failed)
        }
    }
    return all + folder
}

/**
 * Where a walk is: in the folders with these [ids], from the drawer's top down, [depth] folders
 * below the pick. A folder that's one of them is a link back up, as Samba shows a link to a folder:
 * as the folder itself, with the folder's own id. Gone into, it would be walked round for ever.
 * Only where [linksLookLikeFolders] can that be: elsewhere a link shows as one, and isn't gone
 * into.
 */
private class Trail(
    private val ids: Set<String>,
    private val linksLookLikeFolders: Boolean,
    private val depth: Int = 0,
) {
    /** The trail in [folder], one of the folders where this trail is. */
    fun into(folder: Entry) = Trail(ids + listOfNotNull(folder.id), linksLookLikeFolders, depth + 1)

    /**
     * Whether [entry], where this trail is, leads back up: it has the id of a folder on the trail,
     * or, where links look like folders, has none and is further down than real folders go, as a
     * link round and round on a server that gives no ids would be.
     */
    fun loopsAt(entry: Entry): Boolean {
        if (!entry.isFolder) return false
        val id = entry.id ?: return linksLookLikeFolders && depth >= JobRun.DEEPEST
        return id in ids
    }
}

/** A free place in [path] for a folder whose name another beside it has but for case. */
private fun apart(name: String, path: String, names: MutableSet<String>): String {
    val free = freeName(name, isFolder = true, names)
    names += free.lowercase()
    return join(path, free)
}

/**
 * Gives the copy at [path] its original's date, [modified], if that's known: it says when what's in
 * it last changed, not when it was copied. Where dates can't be set it keeps the one it has.
 */
private suspend fun FileSystem.keepDate(path: String, modified: Long) {
    if (modified <= 0) return
    try {
        setModified(path, modified)
    } catch (e: FileSystemException) {
        if (e is FileSystemException.Unreachable) throw e
    }
}

/** The file at [path], open to write from [start] on; null if this file system won't. */
private suspend fun FileSystem.writingFrom(path: String, start: Long): OutputStream? =
    try {
        writeAt(path, start)
    } catch (e: FileSystemException) {
        if (e is FileSystemException.Unreachable) throw e
        null
    }

/**
 * Copies [input] into [output], which holds [start] bytes already. Says how many it holds then, and
 * tells [holding] with each piece.
 */
private suspend fun pump(
    input: InputStream,
    output: OutputStream,
    start: Long,
    holding: (Long) -> Unit,
): Long {
    var wrote = start
    val buffer = ByteArray(JobRun.CHUNK)
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = input.read(buffer)
        if (read < 0) break
        output.write(buffer, 0, read)
        wrote += read
        holding(wrote)
    }
    return wrote
}

/** Every failure a file system can report, as the reason a file didn't make it. */
internal fun reasonOf(e: FileSystemException): Failure.Reason =
    when (e) {
        is FileSystemException.NotFound -> Failure.Reason.NotFound
        is FileSystemException.AccessDenied -> Failure.Reason.AccessDenied
        is FileSystemException.NoSpace -> Failure.Reason.NoSpace
        is FileSystemException.Exists -> Failure.Reason.Exists
        is FileSystemException.NameTooLong -> Failure.Reason.NameTooLong
        is FileSystemException.Unreadable -> Failure.Reason.Unreadable
        is FileSystemException.Unreachable -> Failure.Reason.Unreachable
        is FileSystemException.Incompatible -> Failure.Reason.Incompatible
        is FileSystemException.Unexpected -> Failure.Reason.Unexpected
        is FileSystemException.AuthFailed,
        is FileSystemException.BadKey,
        is FileSystemException.SecurityKeyNeeded,
        is FileSystemException.GuestRefused -> Failure.Reason.LoginRefused
        is FileSystemException.LetInAsGuest -> Failure.Reason.LetInAsGuest
        // The share is gone, and what was in it with it.
        is FileSystemException.ShareMissing -> Failure.Reason.NotFound
        is FileSystemException.HostKeyUnknown,
        is FileSystemException.HostKeyChanged -> Failure.Reason.KeyChanged
    }
