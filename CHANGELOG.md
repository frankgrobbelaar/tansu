# Changelog

What changed in each version of tansu, newest first, in plain words. A release moves what's under
"Unreleased" under its version; see [docs/releasing.md](docs/releasing.md).

## Unreleased

## 0.7.0 - 2026-12-29

Links on an SMB share can be deleted and moved without losing what they lead to, a picture on show
has a menu, and folders on a server open quickly while files are copied.

- Deleting, moving or renaming a link on an SMB share leaves what it leads to alone, whether the
  link was picked or is in a folder that was. On a server with newer software (Samba 4.20 and on, or
  Windows), a file it led to could go in its place, and on any Samba server so could what was in a
  folder. Where the server can't delete a link by itself, it stays, and the job says why.
- A picture on show can be shared, with the button at its top, and renamed, deleted, looked up or
  opened in another app from the menu beside that. One on a server can be downloaded there too, into
  the phone's Download folder.
- Settings shows the first few changes of a new version, with the rest a tap away, so Download and
  install is in sight without scrolling.
- Folders on a server open quickly while files are copied to or from it, as copies have a connection
  of their own. On a slow connection, a folder could take several seconds to open meanwhile.
- A copy whose server drops out for a while goes on showing how far it got, where it seemed to start
  again from nothing until the server was back.
- Pictures, videos and music copied, moved or saved onto the phone show in Gallery and other apps at
  once, where they stayed out until Android next looked for new ones.
- Sorted by date, folders that changed today are in the right order among themselves too.
- A folder on a Samba share with a link in it to a folder elsewhere no longer takes on the dates of
  what's there.
- Tapping the Back arrow of a picture, video or PDF twice goes back once, where it closed tansu.
- When a single file couldn't be copied, moved or deleted, tansu says why, where it only said that it
  couldn't be done.
- A name on the phone can change from small letters to capitals, or back, where nothing happened.
- A server's picture or video left open is still there after Android has ended tansu behind another
  app, where it said it couldn't be shown.
- Turning the phone keeps an open Rename, Delete or Details, and the copy or delete that was waiting
  as Android asked about notifications. Details can be scrolled when they don't all fit.
- The clock and battery over a picture, video or PDF stay light when the phone is turned right round,
  where they went dark on dark.
- An SFTP server whose key was trusted before 0.5.1 is known by the kind of key it has once tansu
  has connected to it again. Adding a newer kind beside it, as an upgrade can, no longer makes tansu
  say its key has changed.

## 0.6.0 - 2026-12-28

Folders, pictures and files on servers open much sooner, and dates are right: a folder's says when
anything in it last changed, and a copy keeps its original's.

- A folder on an SMB server shows what's there now each time it's listed. On a server with newer
  software (Samba 4.22 and on), tansu could go on showing old names, sizes and dates, even when
  pulled down to refresh.
- "Today" and "Yesterday" stay right past midnight, where a folder left open went on saying them the
  next day. A file whose date isn't known shows none, rather than 1 Jan 1970.
- Copied, moved and saved files and folders keep their dates, where they all said they changed the
  moment they were copied.
- A folder's date says when anything in it last changed, in the folders inside it too, where it said
  only when something was last put straight into it or taken out. In a very big folder tansu looks
  only where things changed last. Sorting by date goes by that too. Folders on servers also say how
  much they hold.
- Folders on a server open at once: tansu looks into those in sight ahead, and shows a folder it
  has listed before as it was while it lists it again.
- Going back up finds a folder scrolled to where it was, and a list at its top stays there when it's
  sorted another way.
- Pictures on a server show their thumbnail at once, where the screen stayed black until the whole
  picture was in, and the ones on either side come down ahead, so a swipe doesn't wait.
- Files come down from an SMB server faster, the more so the further off it is, as over Tailscale, or
  the quicker the network.
- Folders on an SFTP server that's far off, as over Tailscale, list in about half the time, and big
  ones in a third.
- Files copy from an SFTP server up to twice as fast on a quick network, and the first folder opened
  on one comes about half a second sooner.
- A server's file opened before opens at once, unless it has changed since: tansu keeps the last
  512 MB of them in its cache.
- Replace replaces only the file you were shown. If it was saved again before the copy got to it,
  both are kept.
- Paste here can be tapped once tansu knows what's in the folder, so it always asks about a name
  that's already there. Tapped sooner, it kept both without asking.

## 0.5.1 - 2026-12-14

Deleting on Samba no longer follows a link back up; servers say why they can't connect, SFTP
files come down once, and a name too long for the phone says so before it's copied.

- Typing in a server's details no longer pushes the form up under the status bar: the form makes
  room for the keyboard instead.
- When an SFTP server's connection breaks just as tansu sends something, as when the phone moves
  from Wi-Fi to mobile data, tansu connects again, where it could close.
- A file a server can't read or write, as one another program has locked on an SMB share, fails
  on its own and the job goes on, rather than pausing the job as if the server were lost.
- Anything unexpected from an SMB server on a connection that's up counts as a dropped
  connection, where tansu could close.
- Something unexpected going wrong as tansu connects to a server, neither the network nor the
  login, says what it was, rather than that the server is out of reach after seconds of trying.
- A damaged private key file says it can't be read, where tansu could close. A key that signs
  in only with a security key plugged in, which tansu can't use, says so.
- An SFTP server tansu has no way of connecting to, as one that takes only very old or very new
  ciphers, and an SMB server that turns guests away, as Windows 11 does, say so at once, rather
  than being tried for ten seconds and shown as out of reach.
- A login an SMB server lets in only as a guest, as Samba does a username it doesn't know, says
  so, and to check the username or sign in as a guest, rather than being saved or browsed with a
  guest's access. A server saved that way before says so in Browse.
- Signing in as a guest where the server's guest account is off says the server doesn't let
  guests in, rather than to check a username and password there aren't.
- Something tansu didn't expect going wrong while it checks a server's details goes back to the
  form, saying what it was, rather than closing tansu.
- An SFTP server that adds a newer kind of key beside the one trusted, as an upgrade can, is no
  longer said to have changed its key: tansu asks for the kind of key it trusts first. This holds
  for keys trusted from this version on.
- A folder on an SFTP server holding a link the server won't let tansu follow opens, showing the
  link, where tansu said it wasn't allowed in.
- Deleting a folder on a Samba share that holds a link back up to a folder it's in, which Samba
  shows as an ordinary folder, no longer deletes what's in the folders above it, nor goes round and
  round; copying or moving it no longer takes them along. The link, and the folders holding it,
  stay where they are, and the job says why. A Samba link to a folder elsewhere still looks like an
  ordinary folder, so deleting the folder that holds it empties the folder it points to, as in
  0.5.0.
- A file whose name is too long for the phone, as a long Japanese name from a Windows share can
  be, fails saying so before it's copied, where it said it couldn't be read or written once it
  had all come down. Tansu doesn't rename it.
- Opening or sharing a server file whose name is too long for the phone works: the copy lent to
  the other app gets a shorter name, keeping its extension, where tansu could close. A connection
  that drops just as a fetched file finishes no longer closes tansu either.
- Files copied or opened from an SFTP server come down once: tansu asked for up to 4 MB more of
  each than it needed, so a folder of photos sent nearly twice the data.

## 0.5.0 - 2026-11-13

Jobs survive Android closing tansu and carry on where a file broke off; quicker photo grids,
the shares on a NAS, and text that reads in dark mode.

- Jobs survive Android closing tansu: one that was running, waiting or paused comes back paused
  the next time tansu opens, to carry on where it was. A delete comes back cancelled, so it never
  takes files that arrived since.
- A big file whose copy breaks off, as when the phone moves from Wi-Fi to mobile data, carries on
  from where it was, rather than starting again; so does one paused part-way and resumed. A link
  that drops now and then keeps a job going, as long as each go gets further.
- Pictures in the grid show much sooner from servers, and at once when you come back to a
  folder, even after tansu restarts: for a photo from a camera, tansu reads only the small
  picture saved inside it, not the whole photo, and it keeps the thumbnails it makes.
- When an SMB server has no share by the name given, tansu lists the shares it does have. In
  Browse, tapping one points the drawer at it; in the server form, it goes in the Share field. A
  share the server has but can't open, as when its disk isn't mounted, says just that.
- Pasted files show up in the folder as they land, rather than when the whole job ends.
- A job's detail opens each picked folder to show the files in it, and where each stands.
- Replace replaces only the file you chose to replace: one saved again since is kept, beside the
  copy. A move never deletes a copy that's changed on the server since it was made.
- An empty folder, or a message about a server, can be pulled down to look again, as a folder of
  files can.
- The Add a server chip beside the drawers shows until you've added a server; then it's in More
  and Settings, so the drawers fit on a narrow phone.
- In dark mode, text on the first run and in Save to (sharing into tansu) is light, where it was
  black and hard to read.

## 0.4.4 - 2026-11-13

Servers that are slow to answer, as over Tailscale, are waited for, and say why when they can't
be reached.

- Servers that are slow to answer, as a NAS reached through Tailscale often is while it wakes up,
  are given more time and tried again before tansu says it can't reach them. Browse says when
  it's waiting for one.
- When a server can't be reached, tansu says whether it didn't answer, has a name that isn't
  known, or turned the connection away, and what to check for each.
- Pictures, videos and files open from SMB servers much faster over Tailscale: tansu reads them
  256 KB at a time, where it read 8 KB.
- A big file whose copy breaks part-way, as when the phone moves from Wi-Fi to mobile data, is
  tried again, rather than pausing its job at once.
- The Share field takes a whole address too, such as smb://nas/Media.

## 0.4.3 - 2026-11-13

One more fix for moving folders.

- An empty folder moved as the job was paused no longer fails as missing when it resumes.

## 0.4.2 - 2026-11-13

A few more corners of moving files made safe.

- A move paused at just the wrong moment can no longer take the file it was replacing for its
  own copy, and it leaves an original that changed while the job was paused.
- A moved folder the server can't yet say is gone no longer fails the rest of the job, and a
  folder that disappeared before its move began says so.
- Opening tansu again from Recents no longer jumps back to a finished job's folder.

## 0.4.1 - 2026-11-13

Copying and moving that hold up when a server's answer goes missing, and a handful of fixes.

- Moving with Replace replaces a different file the same size, as asked; only the very file
  being moved, reached another way such as through a second drawer on the same disk, is kept. A
  move leaves the original where it is if it changed after it was copied.
- A server's lost answer as a file is named no longer leaves a second copy, even when the job
  stops right then and another file goes first when it resumes. A dropped connection never makes
  a rename twice, and a move within an SFTP drawer whose answer was lost no longer says the file
  is already there.
- Files shared from apps that don't say how big they are save rather than fail; one that does
  and arrives short still fails.
- A job's detail marks a folder done as soon as everything in it is, and a cancelled job's
  picks that never went as stopped. A moved folder that couldn't be removed is tried again when
  the job resumes, and two folders whose names differ only in case keep their places.
- Renaming on a server whose connection had quietly dropped works the first time.
- Only tansu's own notifications can open a folder in it, and a finished job's notification
  still does after Android has closed tansu; a cancelled job's opens tansu. Choosing where to
  save a share no longer hides how other jobs ended.
- A version on offer stays on offer when GitHub doesn't answer as tansu starts.
- Videos keep the screen on only while they play. A PDF closed as it opens is let go of.

## 0.4.0 - 2026-11-13

A safer copy again, steadier viewers, and the small things.

- Copying is safer again. A file is checked against where it came from before it takes its
  name, so one still being written is caught rather than copied short; a move never replaces
  the very file it's moving; a server's lost answer no longer leaves a second copy; two folders
  whose names differ only in case stay apart on the phone and SMB; and long names fit.
- A job's detail lists what was picked, each with where it stands: waiting, on it now, done,
  skipped or not done. A refusal names the drawer that said no, and a refused login or a changed
  key says so.
- Tapping a finished job's notification opens the folder its files went to. While tansu is in
  front it says how a job ended itself, without a notification too.
- Videos keep the screen on, keep playing when the phone turns, and pause for a call or when
  headphones come out. Pictures, videos and PDFs reach the screen's edges, and a PDF with very
  tall pages no longer stops tansu.
- Replace works on SFTP servers that can't rename over a file in one step.
- Settings › About lists the open-source work tansu is built with, and its licences.

## 0.3.0 - 2026-11-13

Pictures, videos and PDFs in tansu, search and sort, and copying made safer still.

- Pictures, videos and PDFs open in tansu. Swipe through a folder's pictures and pinch or
  double-tap to zoom; videos play straight from the server as they stream; PDFs scroll with the
  page you're on. Anything else still opens in another app.
- Search a folder by name as you type, with what matched in bold.
- Sort by name, date, size or type, either way round, from Sort and view in the menu or in
  Settings. Any folder can be a grid instead of a list, with its pictures showing, and remembers
  it.
- Copying is safer still. A file only appears under its name once it's whole, so a stopped or
  cancelled job never leaves a broken file behind. A file that turns up while a job is paused is
  kept beside it, never written over, and Replace swaps the new file in in one step.
- Resuming or retrying a copy into an existing SFTP folder works with OpenSSH servers, and a full
  SFTP disk says so instead of waiting.
- A new version stays on offer in Settings after tansu closes.

## 0.2.0 - 2026-11-13

Settings, updates that arrive in the app, and safer copying.

- Tansu is in the share sheet: share any number of files from Gallery, My Files or any app, pick
  a drawer and folder (it starts where you saved last time), and tap Save here. The save runs in
  the background and you're back where you were.
- Settings: light, dark or as the phone is; your wallpaper's colours if you like; hidden files in
  Browse; and your servers, to edit or add.
- Copying and moving are safer. Names that differ only in case count as a clash, a Replace keeps
  the original until the new copy is whole, Cancel never removes anything but the file it was
  writing, and deleting a link on an SFTP server leaves what it points to.
- A folder that can't be read or made no longer stops the app: it's listed with the files that
  didn't make it, and the next job goes on. A full disk says so at once.
- Uploads to SFTP servers that run OpenSSH, as most NAS boxes do, no longer stall on files over
  256 KB.
- Tansu updates itself. Once a day it asks GitHub for a new version (you can turn that off in
  Settings), shows what's new, and Download and install hands it to Android to confirm. Nothing
  about you is sent.

## 0.1.0 - 2026-11-13

The first version.

- Browse the phone's storage: folders first, every folder's count, the path to any parent, and
  files opened in the app Android picks.
- Add SMB and SFTP servers, at home or over Tailscale. Tansu checks the details before saving
  anything, shows an SFTP server's key to trust the first time, and keeps passwords and keys
  encrypted on the phone.
- Each server is a drawer to browse just like the phone, with Edit and Remove in its menu.
- When a server can't be reached, its login is turned down, its share is gone or its key changed,
  Browse says so in plain words with the next step.
- Select files and folders with a long press. Cut or copy them, then paste in any folder of any
  drawer; a name that's already there asks Keep both, Replace or Skip.
- Rename, new folder, details, share, and delete, which asks once and says what, how much and
  where.
- Open and share files on servers too: tansu brings them to the phone first, with their progress
  and Cancel, then hands them to the app you pick.
- Every copy, move and delete is a job with its progress, time left and a notification. Jobs keep
  going when you leave tansu, and can be paused, resumed, cancelled and retried.
