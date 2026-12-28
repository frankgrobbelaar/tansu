# Architecture

How tansu is put together. This is the plan; it's updated as the code lands.

## Layers

One `:app` module and one activity, in three layers:

```
UI (Compose screens) → ViewModels (one StateFlow<UiState> each) → repositories → data sources
```

| Package | Holds |
| --- | --- |
| `ui/` | One package per feature (browse, viewer, transfers, servers, settings, share) and `ui/theme` (Kiri) |
| `files/` | The `FileSystem` interface and its phone, SMB and SFTP implementations |
| `servers/` | Saved servers (DataStore) and the credential vault (Android Keystore) |
| `jobs/` | The job queue, the transfer engine and its notification |
| `updates/` | The daily check of GitHub's latest release and the hand-off to Android's installer |
| `TansuApplication.kt`, `AppContainer.kt` | The application and its dependency container, wired by hand |

## Drawers

Every drawer is a `FileSystem`: list, stat, read from an offset, write, create a folder, rename and
delete. Screens and jobs only ever see this interface.

| Drawer | Built on | Notes |
| --- | --- | --- |
| Phone | `java.nio`, with All files access | The phone's shared storage |
| SMB | smbj | SMB 2 and 3 |
| SFTP | sshj | The host key is checked against the pinned one |

Each server has two connections, which open on first use, stay open, and reconnect after a drop:
one for browsing, and one for what's in the files that jobs copy, or that come down for another
app if they're over 4 MiB (`FileSystem.forTransfer`). On one connection, what's asked for waits
behind all that's on its way already. With SFTP over a simulated link of 10 Mbit/s, 40 ms there and
back, with room for 128 KB to queue, a folder that opens in 0.2 seconds took 3.4 as a file came
down, and 0.75 as one went up; with two it takes 0.4 either way. At 4 Mbit/s it was 8.5 and 1.6
seconds, and is 0.7. What queues in the network itself holds up both, though: with room for 1 MB, a
folder takes as long as before as a file goes up, and 1.6 seconds as one comes down. The rest of a
job, such as listing, renaming and deleting, goes over Browse's connection, as it's soon through. A
server that won't let tansu in twice at once has its jobs share that one, each job trying once.

`Drawers` keeps one `FileSystem` per server, and so its connections, until the server is edited or
removed. Library errors become a few typed errors (`FileSystemException`: `Unreachable`,
`AuthFailed`, `BadKey`, `SecurityKeyNeeded`, `GuestRefused`, `LetInAsGuest`, `Incompatible`,
`Unexpected`, `ShareMissing`, `HostKeyUnknown`, `HostKeyChanged`, `NotFound`, `AccessDenied`,
`NameTooLong`, `Unreadable`), which the UI puts into words; nothing else escapes a `FileSystem`. An
SSH server with no way of connecting in common (no key exchange, cipher or the like that both take),
and an SMB server that turns a guest away because it signs every connection, as Windows 11's does,
are said at once, rather than tried for ten seconds and shown as out of reach. A guest turned away
for any other reason, as when the server's guest account is off, is `GuestRefused` too. sshj always
finds having nothing in common itself, as the server sends its list before it could know, and says
so in words tansu looks for; a key exchange failing in any other way, as on a signature that doesn't
check out, is `Unexpected`. A private key kept on a security key (`ssh-keygen -t ed25519-sk`) signs
only with it plugged in, which sshj can't ask for, so it's said to be one. A login Samba lets in
only as a guest or anonymously, as it does a name it doesn't know with `map to guest = bad user`, is
`LetInAsGuest`, which says to check the username or sign in as a guest: a server is never saved, nor
browsed, with a guest's access in place of the login typed.

Servers are given time, because a NAS reached through Tailscale is often waking up: Tailscale
finding its way to it, or its disks spinning up. Connecting has 20 seconds, and each call 30.
`Reconnecting` tries a connection that fails at once (no name yet, no route yet) again after 1, 2
and 4 seconds, but not one that waited out its timeout or that the server turned away; calls that
waited meanwhile share how it went, rather than each trying again. A call that finds the
connection dead, or gets no answer in time, is tried once more on a new connection, unless it
mustn't happen twice: a rename isn't, and a new folder whose answer was lost is looked for before
it's made again. A dead connection is hung up at once, without waiting on the server.
`Unreachable` says what the network said (no answer, no such name, or turned away), and Browse
and the server form say what to check for each. Browse says it's waiting for the server once a
listing has taken 3 seconds.

sshj (0.41.2) has a race: a request that breaks as it's sent leaves the connection half-written,
while sshj says it's still connected until it reads the connection's end, and the next request
trips over what was left with a runtime exception, not an I/O one. So any runtime failure of
sshj's on a connection that's up counts as a dropped connection, and so does an SFTP stream's
failure, runtime or I/O, which marks its connection lost, so the next call connects anew rather
than tripping. A key file sshj trips over reading, in whatever way, is one tansu can't open.
Streams fail only with I/O exceptions, as streams do: the server refusing a read or write (a full
disk, no access, or a disk it can't read) is a refusal, which fails that file at once; anything
else is the connection, which jobs wait out. smbj's failures are told apart the same way: any
runtime failure of its own on a session that's up is a dropped connection, and a stream the server
turns down (a full share, a lock or a disk error) is refused, while one whose session the server
ended is tried again on a new one. While connecting and signing in, a runtime failure is a dropped
connection only with an I/O failure or a timeout behind it, as when smbj wraps a broken connection
in its own; anything else is `Unexpected`, which isn't tried again, and which the form and Browse
show with what it was.

An SMB folder is asked for each time it's listed. smbj's own `list` (from 0.15.0) keeps what it was
told and says it again without asking, for as long as the server lets it: an SMB 3 directory lease,
which Samba gives from 4.22 on. But Samba can't tell a client of a change made behind it, as by a
program on the NAS itself, so a refresh could go on showing old names, sizes and dates; and smbj can
miss what it is told. So tansu opens the folder itself, without a lease, and lists that.

Sockets to servers send what they're given at once (`PromptSockets`, which sets `TCP_NODELAY`). TCP
on its own holds a small piece back until the last one has been acknowledged, so a request sent
right behind another left a whole trip later, and neither sshj nor smbj turns that off.

An SFTP folder's names are asked for several requests at a time: two, then twice as many in each
round, up to 32, as sshfs does. A server sends about a hundred names for each, and says there are no
more only when it's asked once more, while sshj's own `ls` waits for each answer before it asks
again. With 40 ms there and back, `ls` took 175 ms for a small folder and 900 ms for 2,000 files;
this takes 90 and 290.

SMB reads ask for 256 KiB at a time, so a server across Tailscale isn't a round trip per few
kilobytes, and for the next pieces before they're wanted, up to four at once (`ReadAhead`), so the
round trips overlap. The first piece is asked for alone: whoever reads no further, as for the
thumbnail in the start of a photo, leaves nothing on its way. One read a little at a time, as a
picture is, has two at most. smbj's own stream asks for the next piece early too, but only the one,
and it takes a read the server turns down for the end of the file.

Signed in, and not as a guest, smbj signs every message it sends, unless the server wants them
encrypted instead. So a server signs all it answers, and the one thread that reads the answers
checks each. Android works those signatures out (`SmbSecurity`), on the processor's own
instructions: SMB 3's at about 780 MB/s on the emulator, where BouncyCastle, in Java, managed 88.

SFTP reads ask for the next pieces before they're read. sshj asks for each piece as much as is
read at once, and drops every piece in flight when the server sends one short, as OpenSSH does
any piece asked for over 255 KiB: read 256 KiB at a time, as jobs read, a 3 MiB file came down
nearly twice. So tansu asks sshj for 32 KiB at a time, which a server sends whole, and fills each
read from as many pieces as it takes, so a copy still writes 256 KiB at a time. A stream read in
big pieces from the first, as a copy's is, keeps 64 in flight (2 MiB, as OpenSSH's own sftp
does, and as much as sshj lets the server send at once); one read a little at a time keeps 16, as a
picture is, or its start for the thumbnail in it. So little is asked for that's never read, as
nothing asked for can be called off, and all that's asked for after on that connection waits behind
it. With 64, going back from a picture as the ones beside it came down left the next folder waiting
3.8 seconds at 10 Mbit/s, and with 16 one second.

SFTP writes go out 32 KiB at a time too, with up to 17 on their way before the server has answered
for the first, as in sshj's own uploads. More would help only on a fast uplink to a server far off,
and stopping a job waits for them all. Any of them can be lost with the connection, so a job writes
more than that of a file's end again when it carries on with it (`FileSystem.UNSURE_END`).

A link shows as what it points to, flagged as a link: on the phone, on SFTP, and on a Windows
share, where a link or junction is a reparse point. On SFTP, a link that points nowhere, or where
the server won't let tansu look, shows as the link itself, rather than failing the folder it's
in. Samba shows a link to a folder as the folder itself, with the folder's own file id
(`Entry.id`), in a listing and from `stat`, so a walk knows a link back up to a folder it's in, or
to one above where it began. A link to a folder elsewhere shows only from the inside: the `..` in
its listing is the folder that one is really in, not the one the link is in, so what's listed there
is marked (`SmbLinks`, `Entry.isBehindLink`). That's not believed of a server that's wrong about a
folder's `..`, as some give none, or one that means nothing. If the server hasn't been right about
one yet, as when a job goes on after Android ended tansu, it's put to the test with a few folders,
and with one in each, as the first may all be links. A link to a folder right beside it can't be
told that way: the two list as one folder under two names, with the same id and dates, so both are
marked (`Entry.hasTwin`), and nothing says which of them is the link. Samba 4.11 to 4.16 can make a
folder's id out of a date, which folders made at once then share. Such an id is below zero, and
counts only along with when the folder was last written to. Dates alone never say that two folders
are one: folders copied along with theirs, or out of one archive, have the same.

Deleting and renaming are for the link itself, never for what it leads to. On SMB that takes some
care (`SmbFileSystem.onItself`), as servers go about a link in four ways:

- Windows, and Samba from 4.22 on, open the link itself when asked to (`FILE_OPEN_REPARSE_POINT`).
- Samba 4.20 and 4.21 open what the link leads to, whatever they're asked. Tansu asks for the path
  they have for what they opened: if that's in another folder than the link, or is something else
  beside it, the link is left as it is (`FileSystemException.Link`). A name that Windows wouldn't
  take, such as one with a colon, is listed as another, so a different name alone doesn't make it a
  link. Then the folder is listed, to see whether anything else there is the same file. Folders are
  compared by their ids as well as their paths, as Samba 4.17 to 4.19 has a link to a folder by its
  own path, but the files in that folder by where they really are.
- Samba before 4.20 goes by the name it's given, so the link goes. If it leads to a folder, though,
  Samba won't delete it unless that folder is empty.
- With `wide links` on, so links may lead out of the share, any Samba goes by the name, and won't
  delete a link to a folder at all.

`SambaVersionsTest` has all four, but for Windows, against real servers.

An SMB share that isn't there comes with the shares the server does have: Browse offers them in
place of the missing one, and saves the one tapped as the drawer's share, opening it at its top,
since a folder in the old share may not be in the new one; the server form puts it in the Share
field. A share the server does list is there, but won't open: Samba says a share isn't there when
it can't open the share's folder, as when its disk isn't mounted. Tansu says so, with Try again,
rather than offering the same share. smbj can't list shares, so `files/Srvsvc.kt` writes the one
call needed by hand, as plain bytes: MS-SRVS NetrShareEnum at level 1, in DCE/RPC over the srvsvc
pipe on IPC$. `SmbFileSystem.shares()` signs in with an `SMBClient` of its own, since a client
lends its open connection to everyone who connects to the same server and hanging up would end the
drawer's too. It binds to the pipe, asks, reads the answer to its last fragment, and hangs up. An
answer over 1 MiB, or still coming after 30 seconds, fails: no list of shares comes near either,
so the server is broken, or means harm. Only disk shares are offered, not IPC$, printers or
special shares like C$. When the server can't say, the message stands alone, with Edit server.

BouncyCastle is registered in full at start-up, in place of Android's cut-down copy, because
sshj's key exchanges need it; smbj uses it to sign in, and to encrypt where a server asks for that.

SSH asks for AES-GCM first, worked out by Android (`SshConfig.kt`), which uses the processor's own
AES instructions. sshj's first choice, ChaCha20, is worked out in Java by BouncyCastle: on the
emulator, with the network all but out of the way, it took 40% of a download's time, and files came
down at 16 to 22 MB/s, where they now do at 27 to 45. A server whose own processor has no AES
instructions, as an old ARM one may not, does spend more on it than on ChaCha20. One without AES-GCM
gets what sshj would have asked for. Every connection shares one sshj configuration, made in the
background as soon as there's an SFTP server, as making the first takes about half a second:
BouncyCastle goes through all it can do again for each thing it hasn't been asked for before.
Nothing goes to the server for that.

## Remembering and looking ahead

Every drawer's file system is wrapped in a `RememberingFileSystem`, so browsing doesn't wait on a
server where it needn't. A listing always asks the drawer, and what the folder held is kept in
memory. Opening it again shows that at once, while it's listed anew behind it. What tansu changes
itself, jobs included, is forgotten as it changes, so a file just deleted doesn't show again for a
moment; the folder's row counts it, and says today, without asking again. Nothing goes on the
phone's storage: tansu keeps no record of the user's files, so once it has closed, a folder's first
listing waits for the server.

There's room for about 30,000 entries a drawer, and one folder, however big, takes up no more than a
quarter of it. What a job or a look only passed through makes way first. Then it's those the user
opened (`open`, where a job calls `list`), down to half of the room, and then those looked into for
being in sight, each time the one wanted longest ago before the rest.

While a folder is on screen, Browse and Save to look into the folders in it (`lookAhead`): those in
sight, then the next ten, eight at a time. Each is listed first, for how much it holds, which is
also what shows at once if it's opened. After that comes its date. A folder's own date moves only
as something is put straight into it, taken out or renamed, so `Photos` would say last year with a
photo from today in `Photos/2026/12`. Tansu goes on down for the newest thing in it
(`Entry.newest`): into the folders that changed last first, up to 24 of them on a server and 200 on
the phone, and no further than something from today, as a row says only the day. In a tree bigger
than that it's the newest thing in the ones tansu got to, so it can be older than the truth. Hidden
files and folders, links, and dates more than a day ahead, as a camera with its clock wrong gives,
don't count. On a share, where a link can look like the folder it leads to, a folder's own date
counts for the one it's in only once it's been looked into, which tells the two apart. Until a
folder has been looked into, its row leaves the date out, rather than show one that may be wrong;
one that can't be looked into goes by its own.

What was found out in the last five minutes isn't asked for again, unless tansu has changed
something in the folder since, the folder's own date is another by now, or the one it's in is
pulled down to refresh. Something newer seen further down, as when the user goes there or tansu
changes something, counts for every folder above it as well, even past where a look would have
stopped. Only a look that gets through the whole of a folder can give it an older date again.

Sorted by date, folders move as their dates come in, so those are filled in together once they're
all known, or every 2 seconds while that takes longer, but not while they're being scrolled past.
Something from today isn't enough to tell which came last, so those are then looked into as far as
the rest, and put in order among themselves. That's for the first 200: in a folder with more, the
rest go by their own dates. So do those a look didn't get to when the server stops answering, which
isn't said until the server is next needed: nobody asked for the look.

## Jobs

- A job (`jobs/Job.kt`) is an operation (copy, move or delete), what was picked, where it came from
  and where it goes. `Jobs` is the queue: one job at a time, in order, each able to pause, resume,
  cancel and retry. `JobRun` carries one out.
- While anything is queued or running, `TransferService` (a data sync foreground service) keeps
  tansu alive and shows the running job in a notification, with Pause and Cancel. It stops when
  the queue is empty. Unless tansu is in front saying so itself, the last job's ending stays in the
  shade; tapping it opens the folder its files went to, through `ShowFolder`, an activity alias
  that isn't exported, so no other app can steer tansu that way. Opened again from Recents, that
  way in is an old request, and ignored. User-initiated data transfer jobs were the first plan, but Android makes them
  wait for a network, which a copy on the phone alone doesn't need.
- A copy streams 256 KB chunks from one `FileSystem` to another, reporting progress as it goes. A
  move within a drawer is a rename; across drawers it copies, checks the size, then deletes the
  original. Folders are walked first, so the job knows how much there is. A file whose copy breaks off,
  as when Tailscale moves from Wi-Fi to mobile data, carries on from where it was rather than
  starting again, whether the job tried again by itself or was paused and resumed: its hidden
  half stays, and the job writes on from its end, less the last MiB, which a broken connection
  may have left with gaps (SFTP has up to 17 writes of 32 KiB on their way). It does so only for
  the file the half is of (two paths can share a hidden name's short hash), and only while the
  source still has the size and date a fresh look gave when the half was begun, before it's
  carried on with and again after; otherwise the file starts again. Afterwards the half must hold
  exactly what was written, so a source that shrank meanwhile fails the file rather than leaving
  a stale tail. Files of 1 MiB or less, and files shared from other apps, which may not say when
  they changed, always start again, as does a file on a server that won't write part-way into
  one. A job has one hidden half at a time: another file's, left when it stopped, goes as soon as
  a different file begins, and one never reached, say because its file is gone, goes when the run
  ends.
- Name clashes are settled before the job starts (Keep both, Replace or Skip, per name), telling
  names apart without case, as the phone and SMB do. A job remembers where each pick went and
  which files are done, so a paused, resumed or retried job carries on without asking again or
  doing anything twice.
- Nothing is written over by accident. Every file is written under a short hidden name of the
  job's own (`.tansu-<token>-<hash>`: the token random per job, the hash of the source's path, so
  the name stays the same wherever the file ends up) beside where it goes, checked against the
  source's size (unless another app shared it, which may not say), and only then takes its name: with a rename that fails if the name
  is taken, so a clash the listing missed (or a file that arrived while the job was paused) keeps
  both, or, when the user chose Replace, with a rename that replaces the old file in one step:
  only the very file they were shown, by its size and date. One saved again since, as a job resumed
  later may find, or one that shows as it was last time while its folder is listed again, is kept
  beside the copy. A half-written file is never visible under a real name, and it's the only thing
  Cancel removes.
- The job remembers every file it named, and never replaces one of them; nor does a move replace
  the very file it's moving, reached another way (a link, or a second drawer on the same disk):
  that shows as the hidden file appearing beside the original too. Two folders whose names differ
  only in case stay apart, both remembered. A rename whose answer was lost is recognised on the
  retry by its hidden file being gone, or by the file being where it was going, so it isn't made
  twice; for the same reason a dropped connection never retries a rename by itself.
- A folder is done once everything in it is, so a resumed or retried job passes it over.
- A copy, a file moved to another drawer and a saved share keep their original's date
  (`FileSystem.setModified`), so they say when they last changed rather than when they were put
  there. A file gets it while it still has its hidden name; a folder the job made gets it once
  everything's in it, the deepest first, as whatever goes into a folder changes its date, and one it
  merged into keeps its own. Another app's shared file has a date if it's from Android's media store
  or an app that gives out documents. Where there's no date to keep, or a server won't have one set,
  it's the day the file came.
- Android keeps a list of the phone's media, which Gallery shows. It follows what tansu renames,
  moves and deletes there, but not what tansu writes: a file made under All files access isn't
  listed until Android next looks through the storage, or is told of it. So a job says where each
  pick has come to on the phone, a folder once it's through or the job stops part-way into it, and
  `AppContainer` has Android look there (`MediaScannerConnection`), in the background. A folder is
  one look, not one for each file: on the emulator 1,000 small pictures took Android 2 s that way,
  and one by one they took the copy itself half as long again. A file that replaced another is given
  its own date again first, as Android 17 went on listing it with the old one's.
- A move remembers each copy it has made until it has checked it and removed the original, so a
  move that stops in between checks that copy rather than making another. The original goes only
  as it was when copied: one that has changed since, or that turns out to be the copy itself,
  stays, and so does the copy. The job keeps what the original said when it was copied, so this
  holds across a pause. A copy that no longer matches, as one edited on the server meanwhile
  wouldn't, is kept too: a move deletes nothing on a guess.
- A job that stops as a file is being named remembers which file it was; resumed, it settles that
  file before any other, so another file can't take its place and the file is never copied twice.
  A hidden file stops being named before it's removed, so a stop as it goes can't pass for a
  naming, and a look the server can't answer counts as not named: copied again, never lost.
  A rename whose answer was lost is done if the file is gone from where it was and is where it
  was going, whether the server's second go says Exists (SFTP) or NotFound.
- A moved folder is done once it's gone from where it was; one that couldn't be removed, or that
  the server can't yet say is gone, is tried again when the job resumes. A folder gone when the
  job resumes counts as moved only if the job had begun removing it, which it remembers first.
- Whatever goes wrong with one file or folder is put against it, and the job and the queue go on.
  A full disk or a refusal fails the file at once; a server that stops answering is retried for
  at least 30 seconds from when it stopped, or from when bytes last went through, so a link that
  drops now and then keeps going, then the job pauses and says which server it lost. How far it got
  stays on show meanwhile, and only its speed drops. Cancelling, even a paused job, deletes the file
  half written; finished files stay.
- Links are never gone through to delete or move what they point to. A delete takes a link by
  itself, and where the server can't, the link stays and the job says why. A picked link is followed
  for what's in it, and a move removes only the link; links inside a moved folder are left.
- A Samba link looks like the folder it leads to, so a walk has to tell it from one
  (`jobs/Trail.kt`). It keeps the ids of the folders it's in, from the drawer's top down: a folder
  with one of those ids is a link back up, which would be walked round for ever, or take the folders
  above the pick along. A pick whose folders above can't be looked at fails, rather than being walked
  without their ids. On SMB (`FileSystem.linksLookLikeFolders`), a folder without an id more than 32
  folders below the pick counts as such a link too, for a server that gives no ids; the phone and
  SFTP show a link as one, so a walk there goes as deep as the folders do. A link to a folder
  elsewhere turns out one as the walk lists it, as going on would empty the folder it leads to. A
  copy takes what that shows, as the folder it looks like.
- A pick with a twin beside it, one of the two a link to the other, isn't gone into to delete or move
  it. A delete tries it as a link, by itself, which a server refuses if it's the folder; the job then
  says that tansu can't tell the two apart. With both picked, a delete takes both. A move takes
  neither, nor two such folders in one it's moving: all that's in them would go with whichever comes
  first, and leave the other empty.
- Writes to SFTP go in 32 KiB pieces: OpenSSH refuses any message over 256 KiB. OpenSSH speaks
  SFTP 3, which can't say "already there" or "disk full": a folder or file that fails is looked
  up to tell the two apart, and a write that fails isn't waited out.
- Saving shared files can't be retried: the other app only lends them while it shares them.
- A name longer than where it's going takes fails that file, saying so: a name on the phone takes
  255 bytes, and a Windows share takes 255 characters, which in Japanese, say, are three bytes
  each. A file manager doesn't rename the user's files, and trying again won't help. The phone
  says how many bytes a folder's names take (`statvfs`, which Android's FUSE passes on from the
  disk), so a name too long fails before the file is read; on an exFAT card, which counts
  characters, the limit it gives is loose. Anywhere else, or past that, the name fails as it's
  given: the phone says so only in words, "File name too long", as it says a full disk.
- A job knows the files in each folder picked for it, as its run found them, so its detail can
  open a folder to show them, each with where it stands; one moved within a drawer goes whole.
- Progress is a `StateFlow` read by the Browse card, the Transfers tab and the notification (which
  updates at most once a second). While Browse is on screen, it lists the folder on show again as
  a running job puts files in it or takes them away (a copy doesn't change where it copies from),
  at most every 2 seconds, so pasted files show up as they land; such a listing that fails keeps
  what's shown. A job's end lists the folder again even if a listing was already on its way.
- Jobs survive Android ending tansu. `Jobs` keeps a log for each job still to finish
  (`files/jobs/<id>.log`, through `FileJournal`): the job as it stood when it last started, as
  JSON, then a line for each change since: what's done, which files it named, where each pick
  went, the move's copies and the hidden file under way. Every change to a drawer goes through a
  wrapper that writes down what changed before the step, so a log never knows less than the
  drawers show: ending there is the same as a pause just before that step, or just after it with
  its answer lost, which the job already settles. A line cut short as the process ended is left
  out; a log spoiled anywhere else, or of another version (its first line says which), is
  dropped rather than bringing back a job that knows less than it did. When tansu starts, each
  logged job comes back paused for the user to resume, counted on the Transfers tab. Some come
  back cancelled, without their hidden half, as they can't safely go on: a share-in, whose other
  app's files are gone; a delete, which would list its folders afresh and could take what's
  arrived since; and one the user cancelled before its half was cleared away, which a cancel
  marks first and then clears, keeping the log until the half is gone. A job's log goes when it
  ends, and is written afresh when it starts or pauses and every 500 writes, so it stays quick to
  read back. A test ends the process at every step of a copy, a move with clashes, a move within
  a drawer and case twins, then brings the job back and checks every drawer ends as a straight
  run left it; and that a delete, a share-in or a copy changed meanwhile comes back safely.

## Sharing in

`ShareActivity` takes `ACTION_SEND` and `ACTION_SEND_MULTIPLE` for any type and shows Save to: a
drawer and folder picker that starts where the last share was saved. Save here starts a copy job
whose source is `SharedFiles`, a read-only `FileSystem` over the shared content URIs.

Android lets an app read shared URIs only while the activity they were shared with is alive. So
the activity runs in a task of its own (a document, out of Recents), steps back with
`moveTaskToBack` once the job starts, which returns the user to the app they shared from, and
finishes when the job ends.

## Opening files

Videos go through Media3, which reads them straight from the `FileSystem` through
`DrawerDataSource`, so a server's play without downloading first. It opens each read at the position
Media3 asks for, so seeking skips what it passes. Pictures go through Coil (`DrawerImage`): the
phone's from their own files, and a server's from the copy that's fetched to the cache, as Android
needs all of a picture to show any of it. PDFs open with Android's `PdfRenderer`, from the cache for
server files. Other files open in another app through a `FileProvider` URI, after server files are
fetched to the cache. A fetched file is named as its file is, cut to the 255 bytes a name on the
phone takes if need be, keeping its extension so the right app opens it: the copy is only lent to
the other app. Each goes in a folder of its own, as two names cut to fit can come out the same.

Fetched files are kept (`fetched` in the cache folder, 512 MiB of them, where those wanted longest
ago make way), so one opened before opens at once. What was last fetched for another app never makes
way for the pictures looked at since, nor takes up their room: the app may still be reading it, and
never says when it's done. Each is kept by its drawer, path, size and date, and used again only once
the server says those are still what the file has. One that came at another size than it was listed
at, or that has no date, couldn't be told from the next version of the file, so it's used the once.
A file comes down to a folder beside them (`fetching`) and goes in whole.
Removing a server lets them all go. The progress shows once a fetch has taken 0.3 seconds, so a file
that's there already opens without a flash of it.

The viewers are screens of their own (`ui/viewer`), pushed on the place's history like any task.

The picture viewer swipes through the folder as Browse has just listed it, without listing it again.
Until a picture is in, its thumbnail stands in for it, if there's one ready: kept from a grid, or
the camera's own in the start of the file. Once the picture on show is in, or can't be had, the ones
on either side come down too, so a swipe finds them there. Swiped past before it's in, a picture
stops coming down, so the one on show has at most half a megabyte of it to wait for. One that
couldn't be had ahead of time is tried again when it's swiped to.

Its menu does for the picture on show what Browse does for a file picked there, with the same parts:
jobs to delete and to download, which is a copy into the phone's Download folder; `Fetches` for a
server's picture to share or open in another app; and the dialogs in `ui/kit`. A deleted picture
makes way for the next one at once, before its job has got to it, and comes back if it couldn't be
deleted or that was cancelled. One being renamed can't be shared or deleted until that's through, as
neither of its names is sure to find it meanwhile.

How a job ended is said once: by a notification, or by Browse or the viewer, whichever is in front.
`Jobs.finished` has the last one until then, and one that failed isn't pushed out by a later one
that didn't. A rename asked for in the viewer is seen through though the user goes back meanwhile,
and what stopped it is said in Browse, as both say what's in the app's one `Notices`.

Android may end tansu behind another app and bring it back with the same screen open. The servers'
drawers come a moment after the phone's then, so a viewer waits for the one it needs (`whenThere`).
As the phone is turned, an open dialog, and what's to be done once Android's own question is
answered, are kept with Compose's `retain`. It lets go of all that the first frame after the turn
doesn't ask for, so the settings nothing's drawn without are kept too (`collectAsKept`), rather than
read again first.

Grid tiles show thumbnails through the same Coil loader, with a fetcher of their own
(`DrawerThumbnail`). A JPEG's thumbnail is the one the
camera put in its EXIF data, if it's big enough for a tile (a shorter side of 288 pixels or more;
Samsung's are 512 × 384) and has the photo's shape. Only the start of the file is needed, up to
the frame header that gives the photo's size and never past 256 KiB. It's read 8 KiB at a time,
since SFTP reads ahead by the size of each read; SMB still brings its first 256 KiB down in one go,
so a 10 MB photo costs a few hundred kilobytes at most. AndroidX's `ExifInterface` (which Coil
brings anyway) finds the thumbnail in it. The thumbnail's size comes from its header before it's
decoded, and one over 2048 pixels is passed over, so a broken or booby-trapped photo can't make a
bitmap too big to draw. Any other picture is read whole and decoded straight to a shorter side of
384 pixels by `ImageDecoder` (HEIC, PNG and WebP too), and a longer side of 4096 at most, as Coil
makes its own, so a long screenshot can still be drawn: on the phone from the file itself, for a
server's from a copy in the cache, deleted once it's decoded. A server's picture Android can't read
isn't brought down again until tansu restarts. A server's thumbnails are kept as small JPEGs, or
WebPs if they can be seen through, in Coil's disk cache (`thumbnails` in the cache folder, 256 MiB)
by drawer, path, size and date, so a folder seen once shows at once after, even after tansu
restarts; one the phone has no room for is shown all the same. The phone's aren't kept: they're
about as quick to make again.
Each drawer makes four at a time, since they all come over Browse's one connection; a
tile scrolled away before its turn reads nothing, and one cancelled while its picture comes down
closes the stream and keeps nothing.

## Updates

Each time tansu comes to the front, if a day has gone by since the last check and the check is
on, `updates/` reads GitHub's latest release and compares its version with the installed one. The
request names only tansu in its User-Agent. A newer version shows in Settings with the changes from
its release notes, the first three until the rest are asked for, and a dot marks the Settings tab.

A version found is kept in settings, so it's still on offer after tansu closes without asking
GitHub again. Download and install fetches `tansu.apk` into the cache with its progress and
Cancel, checks it against the release's `tansu.apk.sha256`, and hands it to Android's own
installer through the `FileProvider`. That needs `REQUEST_INSTALL_PACKAGES`. The first time, Android asks the user to let
tansu install apps and comes back to tansu, where Install offers the download again. Android checks
the update is signed with tansu's key. The download isn't a job: it's one file that Settings owns,
and the next check clears it away. See [releasing.md](releasing.md).

## Servers and secrets

Server details (name, kind, host, port, share or folder, username) are kept in DataStore.
Passwords and private keys are encrypted with AES-GCM under a non-exportable Android Keystore key,
decrypted only to connect, never logged, and excluded from backups and device transfer. SFTP host
keys are pinned per server with their algorithm (`Server.hostKeyAlgorithm`), which tansu asks the
server for first, as OpenSSH does for a host in `known_hosts`: a server that adds a kind of key
sshj would rather have, as an upgrade or `ssh-keygen -A` can, still sends the one pinned. A key
pinned before tansu kept its algorithm leaves sshj to its own order the first time, and has it
filled in once the server has let tansu in with it. The drawer and its connection carry on as they
were.

Adding a server checks it first: a throwaway connection lists the starting folder with the details
as typed, and only then is anything saved. An SFTP server seen for the first time is refused with
its key, which the user checks and trusts; the check then runs again with the key pinned. Editing
keeps the pinned key unless the host or port changes. A check that fails in a way nobody foresaw,
a library's bug say, goes back to the fields, saying what it was, rather than closing tansu. A
check can't be stopped part-way, so one cancelled, or begun again, may still end later: only the
check under way changes the form.

Android 17 keeps apps off the local network until the user allows it (`ACCESS_LOCAL_NETWORK`, a
runtime permission). Tansu asks when a server is first connected, and Browse explains it if a
server can't be reached without it. Servers reached through Tailscale don't need it.
