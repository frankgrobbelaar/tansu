# Build plan

Tansu is built in small iterations. Each one goes through the same loop before it lands on `main`:

1. **Develop** the slice, test first where it pays off.
2. **Test**: formatting, detekt, Android Lint, unit tests and a build all pass. Screens are checked
   on the emulator against the design boards.
3. **Review**: a fresh review of the change, looking for bugs and for drift from the principles in
   [CLAUDE.md](../CLAUDE.md). Findings are fixed.
4. **Repeat** until the slice is right, then commit and push.

| # | Iteration | What it delivers | Status |
| --- | --- | --- | --- |
| 0 | Foundation | The Gradle project, linting and formatting, CI, the Kiri theme, and the app shell with Browse, Transfers and Settings | Done |
| 1 | Browse the phone | All files access, the file-system interface, the phone drawer, folders and files, the path and back | Done |
| 2 | Servers | Adding SMB and SFTP servers, encrypted credentials, host keys, server drawers, and the problem states | Done |
| 3 | Jobs | Copy, move and delete with progress, notifications, the Transfers tab, pause, resume, cancel and retry | Done |
| 4 | Select and paste | Selection, cut, copy and paste across drawers, clashes, rename, new folder, details, delete, share out | Done |
| 5 | Share in | Tansu in the share sheet, and the Save to picker | Done |
| 6 | Open files | Pictures, videos and PDFs in tansu; other files in another app | Done |
| 7 | Browse extras and Settings | Search, sort and view, grid, hidden files, and Settings | Done |
| 8 | Releases and updates | The `release` branch and its workflow, signing, the downloads page, and the in-app update | Done |
| 9 | Polish | Accessibility, performance, dark theme and the small things | Under way: each job's picks in its detail, the finished notification opening the folder, TalkBack labels on rows, the licences, quick grid thumbnails kept for servers' pictures, folders that open at once and say when anything in them changed, servers' pictures and files that open sooner, quicker copies over SFTP, and a menu for the picture on show |

The release signing key and its GitHub secrets were made on 12 Nov 2026 (see
[releasing.md](releasing.md)); the owner keeps the backup.

A review of iterations 3 to 5 found a crash when a folder couldn't be listed or made, SFTP
uploads over 256 KiB failing against OpenSSH, and three ways to lose a file (names differing only
in case, Cancel after a refused Replace, and deleting a link on SFTP). They're fixed and tested. A second review of those fixes found more ways a paused, resumed or
case-blind job could write over a file; every file is now written under a hidden name and only
takes its real name once it's whole, never over anything the user didn't choose to replace.
A third review, of those and the viewers, found a few more corners (a retried merge into a
case-blind folder, a move onto the very file it moves, lost answers from a server, very tall PDF
pages, streams left open by a cancelled thumbnail); each is fixed and tested where it can be.
A fourth review found that a move with Replace judged "the very file it moves" by size alone,
that a lost answer could still double a file kept beside another or a rename on a dropped
connection, that shared files without a size failed, and a few smaller leaks and races (a PDF
closed as it opened, a folder request shown twice, an update offer lost to a slow start). They're
fixed and tested. A fifth review of those fixes found that a job resumed after stopping mid-name
could still copy that file twice if another went first, that SFTP answers a re-run rename with
Exists, that share-ins had lost their size check, and that the notification's way in didn't
survive Android closing tansu; each is fixed and tested, and a move now leaves an original that
changed after it was copied. A sixth review found that a pause as a refused copy was cleared away
could pass for its naming, that a folder gone before its move began counted as moved, that a
server unable to say a folder was gone could end the job, and that the original's state as
copied didn't survive a pause; all four are fixed and tested. A seventh review found one
regression, an empty moved folder failing as missing after a pause, and nothing that could lose
a file; it's fixed and tested. An eighth review, of carrying on with a file that broke off, found
that a half could be carried on with by another file whose hidden name shared its hash, that a
half never reached stayed behind, that a source rewritten with its date kept or cut short could be
stitched, and that the retry window didn't count progress; each is fixed and tested. Jobs now
survive Android ending tansu, tested by ending the process at every step. A ninth review, of
that, found no step where the log knew less than the drawers, but that a job resumed days later
could act on what had changed meanwhile: a delete could take files that arrived since, a move
could delete a copy edited on the server, and Replace could replace a newer file. A delete now
comes back cancelled, a move never deletes a copy on a guess, and Replace replaces only the file
it was chosen for; long logs are rewritten, a spoiled one is dropped, and a cancel clears its
half before its log goes. All are tested. A tenth review, of listing a NAS's shares and of grid
thumbnails, found that a camera's thumbnail or a very long picture could make a bitmap too big to
draw, that a share the NAS lists but can't open was offered back to no effect, that a share list
had no end, and that listing shares could hang up the drawer's own connection; with smaller
things (a picked share kept the old folder, see-through thumbnails turned black, a full phone
lost a thumbnail, a broken picture came down on every visit, clustered shares were left out and
many shares ran off the screen), each is fixed and tested. An eleventh, of folders remembered and
dated by what's in them, of servers' files kept once fetched, and of the picture viewer, found that
a folder's date or count could be wrong after tansu had changed it itself, that Replace could
replace a file saved again since it was shown, that pictures left part-way held up an SFTP
connection for seconds on a slow link, and that looking at pictures could delete what another app
was still sending; with smaller things, each is fixed and tested where it can be. A twelfth, of
links on Samba shares, of transfers' own connection and of the picture viewer's menu, found that
deleting, moving or renaming a link on an SMB share could take what it leads to, that a folder and
a link to it side by side couldn't be told apart, that Back tapped twice closed tansu, that a
picture given a deleted one's name went out of sight, and that turning the phone lost an open
dialog. Another look at the links found that Samba 4.20 and 4.21 still went through one to something
whose name Windows wouldn't take, or that differs from it only in capital letters, that folders made
at once can have one id on Samba 4.11 to 4.16, and that a move put a folder and a link to it beside
it both under whichever came first; and the tests on real servers, that two folders with the same
date passed for one. With smaller things, each is fixed and tested, the links against four versions
of Samba.

## Left for later

- Videos and PDFs have no Share or menu at their top yet, as pictures do. Boards 4.2 and 4.3 show
  them.
- The time left jumps about on a slow connection, as it goes by the speed of the last second.
- Rename opens without the keyboard: its field has to be tapped first.
- Stopping an SFTP download before its end waits for up to 65 × 32 KiB still on its way, as the
  server answers the close after them: 1.7 seconds at 10 Mbit/s. Fewer would slow copies on fast
  links to servers far away. Going back from a picture as it comes down waits for a quarter of that,
  as pictures share Browse's connection.
- On a Samba share, a link to an empty folder elsewhere isn't told from an empty folder of its own,
  so the folder it's in still takes on that one's date.
- On Samba 4.11 to 4.16, empty folders made in the same moment can pass for one: one inside the
  other for a link back up to it, which a copy or a move leaves out, and two side by side for a
  folder and a link to it, which a move leaves where they are. Both say so.
- Renaming a folder that a job is copying into fails the file it's at, and leaves the half it had
  written there, hidden.
- A folder on its way to the phone when Android ended tansu, and then cancelled, shows in Gallery
  only once Android next looks for new pictures.
- Pictures deleted in the viewer, but whose turn hasn't come as other jobs go first, show again if
  it's left and opened again before that.

## Decided

- Fetching a server file to open in another app, or to share, stays in Browse with its progress
  and Cancel, not a job with a notification: it's one file the user is waiting on, like the
  update download (decided 2026-11-13).
- What folders held is remembered only while tansu runs, not on the phone's storage: tansu stores
  nothing about the user (2026-12-28).
- Tansu doesn't connect to a server before its drawer is opened. On someone else's network that
  would offer the login to whatever has the server's address there (2026-12-28).
