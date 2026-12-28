package io.github.frankgrobbelaar.tansu.files

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.time.ZonedDateTime
import java.util.PriorityQueue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * A drawer's [files], with a memory, so browsing needn't wait on a server. A listing always asks
 * the drawer, and what each folder held is [remembered], for a screen to show at once the next time
 * while it's listed again. [lookAhead] looks into folders before they're opened: they open at once
 * then too, and it finds out what a listing doesn't say of the folders in it, which is how much
 * they hold, and when anything in them last changed.
 */
class RememberingFileSystem(
    private val files: FileSystem,
    /** The most folders listed to find out when one last changed. */
    private val reach: Int = SERVER_REACH,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> ZonedDateTime = ZonedDateTime::now,
    /** The same files over a connection of their own, for what a transfer reads and writes. */
    private val transfers: FileSystem? = null,
) : FileSystem by files, ListsShares, Closeable {
    private val memory = Memory()

    /** Looks ahead take turns to list a folder: listing one asked for never waits behind them. */
    private val turns = Semaphore(AT_ONCE)

    /** Lists a folder on the way to something else, as a job does: it's among the first to go. */
    override suspend fun list(path: String): List<Entry> = list(path, Memory.Wanted.Passing)

    /** Lists the folder at [path] to show it: what's remembered of it is the last to go. */
    suspend fun open(path: String): List<Entry> = list(path, Memory.Wanted.Opened)

    private suspend fun list(path: String, wanted: Memory.Wanted): List<Entry> =
        withContext(io) {
            memory.asking(path) { asking ->
                val at = millis()
                val entries =
                    try {
                        files.list(path)
                    } catch (e: FileSystemException) {
                        if (e.isOfOneFolder) memory.forget(path)
                        throw e
                    }
                memory.keep(
                    asking,
                    Memory.Listing(entries, wanted, at),
                    newestOf(entries),
                    latest(),
                )
                filledIn(entries)
            }
        }

    /** What the folder at [path] held when it was last listed, if that's remembered. */
    fun remembered(path: String): List<Entry>? = memory.listing(path)?.let(::filledIn)

    /** [entries], with what's known by now of the folders among them. */
    fun filledIn(entries: List<Entry>): List<Entry> = memory.filledIn(entries, latest())

    /**
     * Has the next look ahead find everything out again, as someone pulling a folder down to list
     * it anew means it to. What's known shows until then.
     */
    fun doubt() = memory.doubt()

    /**
     * Looks into the folders [wanted], those named first first: into each of them for how much it
     * holds, then on down for when anything in it last changed. It says so each time more is known,
     * to be had from [filledIn]. Folders wanted later take their turn as they're named, and one
     * begun is seen through. What was found out in the last few minutes isn't asked for again.
     *
     * A row says only the day something last changed, so a look is done with something from today.
     * To put folders in order, an [exact] one goes on for whatever changed last.
     *
     * It fails as [list] does if the server is lost; a folder that's closed or gone is passed over.
     */
    fun lookAhead(wanted: Flow<List<Entry>>, exact: Boolean = false): Flow<Unit> = channelFlow {
        val since = millis() - RECENT_MILLIS
        val free = Semaphore(AT_ONCE)
        val listing = mutableMapOf<String, Job>()
        val dating = mutableMapOf<String, Job>()
        suspend fun MutableMap<String, Job>.begin(path: String, look: suspend () -> Unit) {
            if (path in this) return
            free.acquire()
            this[path] =
                this@channelFlow.launch {
                    look()
                    free.release()
                    send(Unit)
                }
        }
        wanted.collectLatest { folders ->
            for (folder in folders) {
                listing.begin(folder.path) { inside(folder.path, since, Memory.Wanted.Next) }
            }
            for (folder in folders) {
                val listed = listing.getValue(folder.path)
                dating.begin(folder.path) {
                    listed.join()
                    date(folder, since, exact)
                }
            }
        }
    }
        .conflate()
        .flowOn(io)

    /** What's in the folder at [path] as of [since], or nothing if it's closed to tansu or gone. */
    private suspend fun inside(path: String, since: Long, wanted: Memory.Wanted): List<Entry> =
        memory.listing(path, since, wanted)
            ?: try {
                turns.withPermit { list(path, wanted) }
            } catch (e: FileSystemException) {
                if (e.isOfOneFolder) emptyList() else throw e
            }

    /** Finds out when anything in [folder] last changed, unless it's known as of [since]. */
    private suspend fun date(folder: Entry, since: Long, exact: Boolean) {
        if (memory.isDated(folder.path, since, exact)) return
        memory.asking(folder.path, deep = true) { asking ->
            val at = millis()
            memory.date(asking, newestIn(folder, since, exact), at)
        }
    }

    /**
     * When anything in [folder] last changed, leaving out its own date, which its row has. The
     * folders that changed last are listed first, and it's done with something from today, which is
     * all a row says, unless it's to be [exact], or once [reach] are listed. They go one at a time
     * to begin with, as that mostly finds it, then ever more at once.
     */
    private suspend fun newestIn(folder: Entry, since: Long, exact: Boolean): Memory.Found {
        val today = now().run { toLocalDate().atStartOfDay(zone) }.toInstant().toEpochMilli()
        val enough = if (exact) Long.MAX_VALUE else today
        val left = PriorityQueue<Entry>(compareByDescending { it.modified }).apply { add(folder) }
        val met = mutableSetOf(folder.id)
        val own = folder.modified.takeIf { it <= latest() } ?: 0
        var newest = 0L
        var listed = 0
        while (maxOf(own, newest) < enough && listed < reach && left.isNotEmpty()) {
            val next =
                List(minOf(listed.coerceIn(1, AT_ONCE), reach - listed, left.size)) {
                    left.remove()
                }
            val looked = coroutineScope {
                next
                    .map { async { it to inside(it.path, since, Memory.Wanted.Passing) } }
                    .awaitAll()
                    .toMap()
            }
            // One with hundreds of files in it counts for several, as it takes that long to come.
            // The folder itself has come already, for how much it holds.
            listed +=
                if (listed == 0) 1 else next.size + looked.values.sumOf { it.size } / FILES_IN_ONE
            // What a link leads to says nothing of the folder the link is in, and nor does its
            // date.
            val folders = looked.filter { (it, inside) -> it == folder || !inside.areBehindLink }
            val inside = folders.values.flatten()
            newest = maxOf(newest, newestOf(folders.keys - folder, looked = true), newestOf(inside))
            left += foldersIn(inside, met)
        }
        val sufficed = left.isNotEmpty() && maxOf(own, newest) >= enough
        return Memory.Found(
            newest = maxOf(newest, newestOf(left - folder, looked = true)),
            own = folder.modified,
            whole = left.isEmpty() || sufficed,
            exact = !sufficed,
        )
    }

    /**
     * The folders among [entries] to look into next, but for those [met]: Samba shows a link to a
     * folder as the folder itself, so one can lead back up.
     */
    private fun foldersIn(entries: List<Entry>, met: MutableSet<String?>): List<Entry> =
        entries.filter {
            it.isOwnFolder && !it.isHidden && (it.id == null || met.add(it.id))
        }

    /**
     * When the last of [entries] changed, of those that say so of the folder they're in too. Where
     * a link can look like a folder, a folder doesn't until it's been [looked] into.
     */
    private fun newestOf(entries: Collection<Entry>, looked: Boolean = false): Long {
        val latest = latest()
        return entries
            .filterNot { it.isHidden || it.isLink || it.modified > latest }
            .filter { looked || !it.isFolder || !files.linksLookLikeFolders }
            .maxOfOrNull { it.modified } ?: 0
    }

    override suspend fun write(path: String, replace: Boolean): OutputStream =
        changing(path) { files.write(path, replace) }

    override suspend fun writeAt(path: String, offset: Long): OutputStream =
        changing(path) { files.writeAt(path, offset) }

    override suspend fun createFolder(path: String) =
        changing(path, more = 1) { files.createFolder(path) }

    override suspend fun rename(from: String, to: String, replace: Boolean) =
        changing(from, more = -1) {
            changing(to, more = if (replace) 0 else 1) { files.rename(from, to, replace) }
        }

    override suspend fun delete(path: String) = changing(path, more = -1) { files.delete(path) }

    override suspend fun setModified(path: String, modified: Long) =
        try {
            files.setModified(path, modified)
        } finally {
            memory.redated(path)
        }

    /**
     * Makes a [change] at [path], which puts so many [more] things in the folder it's in, and
     * forgets what was known of it. One that fails may have gone through all the same, unless it's
     * for what's there already.
     */
    private suspend fun <T> changing(path: String, more: Int = 0, change: suspend () -> T): T {
        var stands = false
        var at: Long? = null
        try {
            return change().also { at = millis() }
        } catch (e: FileSystemException.Exists) {
            stands = true
            throw e
        } finally {
            if (!stands) memory.changed(path, at, more)
        }
    }

    /**
     * The drawer for one transfer, such as a job. What it reads and writes goes over a connection
     * of its own, if there's one for that, so a folder opened meanwhile doesn't wait behind all
     * that's on its way.
     */
    fun forTransfer(): FileSystem = transfers?.let(::Transfer) ?: this

    private inner class Transfer(private val own: FileSystem) :
        FileSystem by this@RememberingFileSystem {
        /** The connection that turned out to work, which it keeps to. */
        @Volatile private var carrier: FileSystem? = null

        override suspend fun read(path: String, offset: Long): InputStream = carrying {
            it.read(path, offset)
        }

        override suspend fun write(path: String, replace: Boolean): OutputStream =
            changing(path) { carrying { it.write(path, replace) } }

        override suspend fun writeAt(path: String, offset: Long): OutputStream =
            changing(path) { carrying { it.writeAt(path, offset) } }

        /**
         * Some servers let tansu in only so many times at once, and say so in as many ways: then it
         * shares the connection there is. A file that's to blame itself fails on that one too.
         */
        private suspend fun <T> carrying(call: suspend (FileSystem) -> T): T {
            carrier?.let {
                return call(it)
            }
            return try {
                call(own).also { carrier = own }
            } catch (_: FileSystemException) {
                call(files).also { carrier = files }
            }
        }
    }

    override suspend fun shares(): List<String> = (files as? ListsShares)?.shares().orEmpty()

    override fun close() {
        listOf(files, transfers).forEach { (it as? Closeable)?.close() }
    }

    private fun millis() = now().toInstant().toEpochMilli()

    /**
     * The last moment a date can say something changed at. A camera whose clock is wrong dates its
     * photos years ahead: nothing changed then.
     */
    private fun latest() = now().plusDays(1).toInstant().toEpochMilli()

    companion object {
        /** On a server, where each folder listed is a few trips there and back. */
        const val SERVER_REACH = 24

        /** On the phone, where it's quick. */
        const val PHONE_REACH = 200

        private const val AT_ONCE = 8
        private const val FILES_IN_ONE = 100
        private const val RECENT_MILLIS = 5 * 60_000L
    }
}

/** Lists the folder at [path] to show it, which a drawer with a memory remembers the longest. */
suspend fun FileSystem.open(path: String): List<Entry> =
    if (this is RememberingFileSystem) open(path) else list(path)

/** These files for one transfer, which a drawer may have a connection of its own for. */
fun FileSystem.forTransfer(): FileSystem =
    if (this is RememberingFileSystem) forTransfer() else this

/**
 * The folders among [entries] to look into with [rows] of them in sight: those, then the next few,
 * for when they're scrolled to.
 */
fun foldersAhead(entries: List<Entry>, rows: IntRange): List<Entry> =
    entries.drop(rows.first).filter { it.isOwnFolder }.take(rows.count() + NEXT_FEW)

private const val NEXT_FEW = 10

/** These, with each folder that wasn't looked into going by its own date, for want of better. */
fun List<Entry>.byOwnDates(): List<Entry> = map {
    if (it.changed == null) it.copy(newest = it.modified) else it
}

/** Whether it's this one folder that can't be listed, rather than anything on its server. */
private val FileSystemException.isOfOneFolder: Boolean
    get() =
        this is FileSystemException.AccessDenied ||
            this is FileSystemException.NotFound ||
            this is FileSystemException.Unreadable

/** What's remembered of a drawer's folders. Any thread may ask, or say something changed. */
private class Memory {
    /** What a folder was listed for: when there's no room for them all, these go in this order. */
    enum class Wanted {
        /** On the way to something else: a date, or what a job copies. */
        Passing,

        /** To be there if it's opened next. */
        Next,

        /** To be shown. */
        Opened,
    }

    /** What a folder held as of [at], which is 0 if that's in doubt. */
    data class Listing(val entries: List<Entry>, val wanted: Wanted, val at: Long) {
        /** How much the folder holds, as its row says it. */
        val count by lazy { entries.count { !it.isHidden } }

        /** The links to other folders in it, by their paths. */
        val links by lazy {
            entries.filter { it.isFolder && it.isLink }.mapTo(mutableSetOf()) { it.path }
        }

        /** Whether the folder turned out a link itself. */
        val isOfLink = entries.areBehindLink

        /** How much room it takes: some if it's empty, and never so much that few others fit. */
        val room: Int
            get() = entries.size.coerceIn(1, MOST_ENTRIES / 4)
    }

    /**
     * What a look found out of a folder whose row said it changed at [own]: the [newest] date in
     * it, whether that's of the [whole] of it, as far as its row goes, and whether it's [exact]
     * rather than just something from today.
     */
    class Found(val newest: Long, val own: Long, val whole: Boolean, val exact: Boolean)

    /** Someone finding out what's in the folder at [path], and in every folder below if [deep]. */
    class Asking(val path: String, val deep: Boolean) {
        /** It changed meanwhile, so what they find out may be from before that. */
        var outdated = false

        /** A folder in it did, so what they find out may have that one's date from before. */
        var inDoubt = false

        fun takesIn(folder: String) = folder == path || (deep && folder.isWithin(path))
    }

    /** What's known of a folder besides what's in it. */
    private data class Known(
        /** Its own date, as the folder it's in was last listed. */
        val own: Long? = null,
        val count: Int? = null,
        /** The newest date a look found in it; null until there's been one. */
        val newest: Long? = null,
        /** Whether that's what changed last, rather than just something from today. */
        val exact: Boolean = false,
        /** The newest date seen in it by anyone who went further than looks have. */
        val seen: Long = 0,
        /** When it was looked into; 0 if what that found is in doubt. */
        val at: Long = 0,
    ) {
        /** The same, to show until it's looked into again. */
        fun inDoubt() = copy(newest = newest?.let { maxOf(it, seen) }, seen = 0, at = 0)
    }

    // Each in the order they were last wanted, so the first is the first to go.
    private val listings = LinkedHashMap<String, Listing>(0, LOAD, true)
    private val known = LinkedHashMap<String, Known>(0, LOAD, true)
    private val asked = mutableSetOf<Asking>()
    private var entriesKept = 0

    /** Lets [find] find out about [path], told if it changes meanwhile. */
    suspend fun <T> asking(path: String, deep: Boolean = false, find: suspend (Asking) -> T): T {
        val asking = Asking(path, deep)
        synchronized(this) { asked += asking }
        try {
            return find(asking)
        } finally {
            synchronized(this) { asked -= asking }
        }
    }

    /**
     * Keeps the [listing] asked for, in which the last thing to change did so at [newest]. A date
     * past [latest] says nothing.
     */
    @Synchronized
    fun keep(asking: Asking, listing: Listing, newest: Long, latest: Long) {
        val path = asking.path
        if (asking.outdated) {
            // How much it holds is near enough, where nothing better is known.
            learn(path, start = false) { it.copy(count = it.count ?: listing.count) }
            return
        }
        // Whoever asked before this and has yet to hear gets an older answer.
        asked
            .takeWhile { it != asking }
            .filter { !it.deep && it.path == path }
            .forEach { it.outdated = true }
        val wanted = maxOf(listings[path]?.wanted ?: listing.wanted, listing.wanted)
        forget(path)
        listings[path] = listing.copy(wanted = wanted, at = if (asking.inDoubt) 0 else listing.at)
        entriesKept += listing.room
        makeRoom()

        learn(path, start = listing.wanted != Wanted.Passing) { it.copy(count = listing.count) }
        for (folder in listing.entries) {
            if (folder.isOwnFolder) meet(folder, start = listing.wanted == Wanted.Opened)
        }
        // Its own date says something of those above it too, now it's known to be no link.
        see(path, maxOf(newest, known[path]?.own?.takeIf { it <= latest } ?: 0))
    }

    /**
     * Something in the folder at [path] changed at [date], so in those above it as well. What's
     * hidden, or behind a link, says nothing of those above it, though: a folder that hasn't been
     * met in a listing may be a link, and one that has may have turned out one.
     */
    private fun see(path: String, date: Long) {
        for (folder in withThoseAbove(path)) {
            learn(folder, start = false) { it.copy(seen = maxOf(it.seen, date)) }
            if (isHiddenName(nameOf(folder)) || !isOwnFolder(folder)) break
        }
    }

    private fun isOwnFolder(path: String) =
        listings[path]?.isOfLink != true &&
            (known[path]?.own != null ||
                listings[parentOf(path)]?.let { path !in it.links } == true)

    /** Learns what the listing [folder] is in says of it. */
    private fun meet(folder: Entry, start: Boolean) =
        learn(folder.path, start) { known ->
            // With another date than it had, something was put in it since, or taken out.
            val changed = known.own != null && known.own != folder.modified
            if (changed) doubtListing(folder.path)
            (if (changed) known.inDoubt() else known).copy(
                own = folder.modified,
                // The phone's listings say how much the folders in them hold.
                count = folder.childCount ?: known.count,
            )
        }

    /**
     * Adds to what's known of the folder at [path]; if that's nothing, only if it's to [start],
     * with what it held if it was listed on the way to something else.
     */
    private fun learn(path: String, start: Boolean = true, more: (Known) -> Known) {
        val before = known[path] ?: if (start) Known(count = listings[path]?.count) else return
        known[path] = more(before)
        if (known.size > MOST_FOLDERS) known -= known.keys.first()
    }

    /** Forgets as many as it takes to be left with room, those wanted least first. */
    private fun makeRoom() {
        dropWhileFull(Wanted.Passing)
        if (entriesKept > MOST_ENTRIES) {
            // The last ones opened get half the room, and what may be opened next the rest.
            val opened = listings.values.filter { it.wanted == Wanted.Opened }.sumOf { it.room }
            dropWhileFull(Wanted.Opened, atMost = opened - MOST_ENTRIES / 2)
            dropWhileFull(Wanted.Next)
        }
    }

    /** Forgets those that were [wanted] so, until there's room again or [atMost] is given up. */
    private fun dropWhileFull(wanted: Wanted, atMost: Int = Int.MAX_VALUE) {
        var left = atMost
        val those = listings.values.iterator()
        while (entriesKept > MOST_ENTRIES && left > 0 && those.hasNext()) {
            val listing = those.next()
            if (listing.wanted == wanted) {
                those.remove()
                entriesKept -= listing.room
                left -= listing.room
            }
        }
    }

    /** What the folder at [path] held as of [since], if that's remembered, now it's [wanted] so. */
    @Synchronized
    fun listing(path: String, since: Long = 0, wanted: Wanted = Wanted.Passing): List<Entry>? {
        val listing = listings[path]?.takeIf { it.at >= since } ?: return null
        if (wanted > listing.wanted) listings[path] = listing.copy(wanted = wanted)
        return listing.entries
    }

    @Synchronized
    fun forget(path: String) {
        listings.remove(path)?.let { entriesKept -= it.room }
    }

    /** What the folder at [path] is known to hold, or is about to be, may say too little by now. */
    private fun doubtListing(path: String) {
        listings.computeIfPresent(path) { _, listing -> listing.copy(at = 0) }
        asked.filter { !it.deep && it.path == path }.forEach { it.inDoubt = true }
    }

    /** Keeps what a look [found] of the folder asked about, as of [at]. */
    @Synchronized
    fun date(asking: Asking, found: Found, at: Long) =
        learn(asking.path) {
            // Its row had an old date of its own if that's another by now.
            val stands = !asking.outdated && (it.own ?: found.own) == found.own
            it.copy(
                own = it.own ?: found.own,
                newest = found.newest,
                exact = found.exact,
                // One that got through the whole of it knows better than anyone before it.
                seen = if (stands && found.whole) 0 else it.seen,
                at = if (stands) at else 0,
            )
        }

    @Synchronized
    fun isDated(path: String, since: Long, exact: Boolean): Boolean =
        known[path]?.let { it.newest != null && it.at >= since && (it.exact || !exact) } == true

    /** Anything may have changed since it was found out. */
    @Synchronized
    fun doubt() {
        // A folder being listed right now is as good as listed anew.
        asked.filter { it.deep }.forEach { it.outdated = true }
        listings.replaceAll { _, listing -> listing.copy(at = 0) }
        known.replaceAll { _, known -> known.copy(at = 0) }
    }

    @Synchronized
    fun filledIn(entries: List<Entry>, latest: Long): List<Entry> = entries.map { entry ->
        val found = if (entry.isOwnFolder) known[entry.path] else null
        if (found == null) entry
        else {
            val own = entry.modified.takeIf { it <= latest } ?: 0
            entry.copy(
                childCount = found.count ?: entry.childCount,
                newest = found.newest?.let { maxOf(it, found.seen, own) } ?: entry.newest,
            )
        }
    }

    /**
     * Tansu gave what's at [path], which it put there just now, its original's date, or may have. A
     * folder said it changed today till then, as may whatever was seen in it, or in the one it's
     * in. Those further up did change today, as it was put there.
     */
    @Synchronized
    fun redated(path: String) {
        val folder = parentOf(path)
        outdate(folder)
        learn(path, start = false) { it.inDoubt().copy(own = null) }
        learn(folder, start = false) { it.inDoubt() }
    }

    /** What's known to be in the folder at [path] isn't so any more. */
    private fun outdate(path: String) {
        asked.filter { it.takesIn(path) }.forEach { it.outdated = true }
        forget(path)
    }

    /**
     * Tansu put something at [path], or took it away or wrote in it, so the folder it's in holds so
     * many [more] things. It did so [at] a moment just now; if that's null it only may have.
     */
    @Synchronized
    fun changed(path: String, at: Long?, more: Int) {
        val folder = parentOf(path)
        outdate(folder)
        for (above in withThoseAbove(folder)) learn(above, start = false) { it.copy(at = 0) }
        // The folder has another date now, which is in the listing of the one above it.
        doubtListing(parentOf(folder))
        if (at != null) {
            see(folder, at)
            if (!isHiddenName(nameOf(path)))
                learn(folder, start = false) {
                    it.copy(count = it.count?.plus(more)?.coerceAtLeast(0))
                }
        }
        // Nothing that was known of a folder there is so of what's there now.
        asked.filter { it.path.isWithin(path) }.forEach { it.outdated = true }
        if (path in listings || path in known) {
            listings.keys.filter { it.isWithin(path) }.forEach(::forget)
            known.keys.removeAll { it.isWithin(path) }
        }
    }

    /** The folder at [path], then each one it's in. */
    private fun withThoseAbove(path: String): Sequence<String> =
        generateSequence(path) { below -> parentOf(below).takeIf { it != below } }

    private companion object {
        /** Some 6 MB of them. */
        const val MOST_ENTRIES = 30_000
        const val MOST_FOLDERS = 5_000
        const val LOAD = 0.75f
    }
}
