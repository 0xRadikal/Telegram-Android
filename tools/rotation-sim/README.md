# Auto-switch simulation

Runs the real `ProxyRotationController` (from the fork), `ProxyCheckScheduler`, `ProxyListsStore`,
`ProxyListsController.failoverBatches` and the core on behavioral stubs. The stubs provide a fake UI-thread clock,
scripted connection states, scripted check answers, in-memory prefs and a working `NotificationCenter`. No device is
needed, and one scenario runs per JVM.

    tools/rotation-sim/run.sh <fork>/TMessagesProj/src/main/java/org/telegram/messenger/ProxyRotationController.java

The scenarios are in `src/org/telegram/messenger/SimTest.java`. They cover:

- a dead proxy, with fresh or stale candidates
- a wrong secret (connects, then drops)
- a working proxy with transient drops
- a network blip
- recovery during a round
- the background (legacy tgnet), with the proxy working or dead
- the user switching during a round
- auto-switch turned off during a round, or off before the drop
- no network
- the second batch, and all candidates failing
- a check that never answers
- invalid settings
- repeated drops
- a stable connection
- round 12: a slow network where connecting takes longer than the timeout (no switching every 5 s); a stalled
  network during failover (nothing stored against the proxies, and the screen checks them again later); a proxy that
  answers its checks but keeps dropping (left once); two proxies whose pings swap ("Prefer the fastest" checks
  again before it switches); a lost answer (a second try saves the proxy); a second try that waits for the network;
  a dead proxy (two failures, then known to fail); the screens reusing results for 15 minutes, and Update
- round 13: "Check Now" answers with the ping, or -1 after a second failure, and its answer leaves the order as it is
  (also when it joins a check already running, or needs a second try), until a check of another kind starts; Delete
  of a selection (the proxy in use stays) with one Undo that puts each back in its place; Save to My Proxies
- round 14: the screens told when checks start; round 15: Check Now starts at once while dead proxies hold every
  background slot
- M5 part 1: the curator check, with Telegram's answers scripted (stubs of TLRPC, TL_keyboard, ChatObject,
  MessagesController, MessagesStorage and ConnectionsManager.sendRequest): verified by the description, by the pinned
  post's button, by the channel's own post; not confirmed, then again a day later; nothing before login; a flood wait or
  no network keeping the verdict; an unknown username, a person or a group instead of a channel; the list naming
  another channel mid-check; the app's cached chat, and a "min" chat resolved first
- M5 part 2: Proxy List cards in chats (stubs of MessageObject, BaseFragment, the add sheet and the proxy screen; chats
  with usernames, forwards and markups): which messages get a card (a channel post, a bot's button, a text link, a group,
  a forward; not a photo, an ad, a restricted message, hidden links, a channel source, or a post with another link's
  preview) and who posted it; a tap, the sheet's download, the add, and "verified by the post" with one request; a card
  for a list the user has (it opens the list, its post counts, a reposter's card does not replace it). The curator check
  with a channel of several usernames, and with a cache entry (a channel or a person) that no longer has the username.
  `SimHttp` serves list downloads (every https URL, from memory; nothing reaches the network), `Uri.parse` and
  `ProxySettings.fromUri` read links as the app does (through the core's parser), and `DispatchQueue` runs its tasks only
  in scenarios that serve downloads.
- round 16: "Remove unavailable": which proxies it takes (a stored failure; not the current, a pinned, a never-checked
  one, one being checked, or one whose row says Available), what leaves the app and what only leaves the list (also in
  My Proxies or another list), the list keeping them out of its updates, and Undo putting each back
- round 20 (what the network lab and the random runs found, REVIEW R181 to R219):
  - downloads: a closed sheet, a newer link and Restore stop a running one, whose late answer changes nothing; what the user
    waits for starts at once, whatever else is being downloaded, and background updates run four at a time, so that a list
    on a slow host holds up no other; the primary replaces a mirror's copy
  - checks on a slow link that they share (`SharedLink`), or on one that was quick a moment ago: fewer at once, so that
    working proxies are not called dead, and no slower where the silence is the proxies' own; a list added right after a
    sweep is checked whole; "Checking" ends where nothing answers, and the network is looked for once a minute
  - auto-switch: it goes only to a proxy that answers now; an outage is not the proxy's fault; a round in vain is not the
    last one, in the foreground; Auto-switch turned on, a shorter timeout, a list added or the app back in front while the
    proxy is down; the best of the user's other lists are asked right after the best of its own, not after all of them; a
    dead proxy that has just been chosen, and how long a second look takes after an outage: a slow proxy, a slow network,
    a silent proxy that Telegram seems connected through
  - a list whose proxies are all blocked while its source has others: updated before its time by auto-switch or by the
    proxy screen, its new proxies asked first; a list of one proxy; and when it may not (updated lately, automatic updates
    off, the background, `Retry-After`, something that works). `SimHttp.down` is a source that does not answer
  - Update tapped while the list's own refresh runs: the user's update takes its place, and only a second tap is refused
  - who goes first among a hundred dead proxies: a row on screen and Check Now, also when the sweep asked for the proxy
    before them, and what a list has just brought; the list in front of the user, the rows that came on screen last, and
    those that worked last time; the rows on screen when the screen opens, on another tab and at the end of a flung list,
    while dead ones hold every place; a list that comes quickly brings back full speed
  - a proxy that answers while the app only looks for the network: available at once, and Check Now has its answer
  - auto-switch and the user's own checks at the same time: a Test All or a Check Now that meets it, an open screen whose
    rows it has asked for, what it still has in the queue once it has decided, and its long tail in a mostly dead list
  - failures that say nothing: from one tunnel into the next, without a network at the end, with nobody who could tell; and
    dead proxies all the same: one question for all of them, none while others answer, one more try and not two
  - the time that the proxy in use has: behind other checks on a slow link, behind another WEB proxy's, and a dead WEB proxy
    that holds up nobody for longer than any other check would
  - the proxy in use dies while the user looks at the proxy screen, or before they open it: when it is asked again, then
    the rows on screen, then all the others and the lists' sources, and what "Connect to the fastest" offers meanwhile and
    after. A connection that drops again and again, one that has held, a drop the proxy survives, a slow reconnect, a
    network on which no connection holds, a choice in the middle of the search, the next proxy that dies as well, another
    screen over the proxy screen, and the network or the app gone meanwhile. `screen()` and its neighbours do what
    `ProxyListActivity` does in its life cycle, in the same order
- round 21 (`SimNames.java`, REVIEW R234, R235, R239 to R241): proxies that have a name, with the app's own `ProxyHosts` between the
  checks and the stub of tgnet, and DNS scripted (`SimDns`). One address of four gets through, or the fifth; the network's DNS
  lies; secure DNS is blocked, or silent in an outage, which is not the same; no DNS answers, and what worked last week is tried;
  the user's choice of DNS; another address for the proxy in use, also when another check has found it; a question lost in an
  outage; a dead proxy that is looked for ever more seldom. And a proxy with the best ping whose connection keeps dropping: it is
  not "the fastest", unless all do, or nobody else is left. Every proxy of the other scenarios has a name as well (a, b, …),
  with one address that DNS gives at once

**Random runs** (`fuzz.sh`, `fuzz/Fuzz.java`). The scenarios above are situations that somebody thought of; R212 to R218 were
combinations that nobody had. So `fuzz.sh` makes runs from a number: a list of 4 to 64 proxies of all kinds, 0 to 90 % of them
dead; a quick, an ordinary or a slow network with up to five outages, some of them without any network; Telegram's
connection as the emulator shows it, with a dead proxy that seems connected for seconds; and a user who opens and closes the
proxy screen, scrolls, tests all, checks one, chooses one, updates, turns Auto-switch on and off and leaves the app, while it
all goes on. A proxy is dead or alive for the whole run, so every verdict can be judged. Then the network stays, the user
only looks, and once nothing is being checked any more these rules must hold: every proxy that works says so and no dead one
does; no row says Checking; the scheduler keeps nothing of what is over; with Auto-switch, Telegram is left with no dead proxy;
Auto-switch has left none that works (unless the network had just come back, or it kept dropping); every Check Now has had one
answer; and no check starts that nobody needs. It also names the runs that took longest, because a queue that stands still
breaks no rule (R218). All clocks are the simulated one here, so results grow old as they do in the app.

In a third of the runs (round 21) each name has up to four addresses, half of the others blocked, and DNS takes up to 2.5 s, or the
phone's lies about most names, or secure DNS is silent; in an outage nobody answers. Telegram is connected only at an address that
gets through. The first 200 of these found the four weaknesses of REVIEW R241 in code that had passed every scenario.

From seed 1,000,000 on there are two lists as well, which share some of their proxies. Their sources change, are slow, or answer
with an error; the user updates them, goes from tab to tab, deletes proxies and takes that back, removes the unavailable
ones, restores, pins, and saves to My Proxies. After one last Update of both, each list has what its source has, in its order
(R219), but for what the user has deleted; nobody is there twice, belongs nowhere, or is in My Proxies without having been put
there; and what is stored is what is shown. The generator was tested as well: seven deliberate bugs on the lists' side, from
"deleted proxies come back" to "Undo leaves the proxy blocked", are each noticed within 150 runs.

From seed 1,500,000 on the user also edits proxies of My Proxies in Telegram's form, into new ones or into those of a list: the
edited one stays in My Proxies, with its name and its pin, and no list changes with that (R228). From seed 2,000,000 on all
checks share one thin line, from EDGE to GPRS, without outages: there 10 s are not enough for every working proxy, whatever the
app does, so how many it calls dead is counted, and all other rules hold as before.

```bash
tools/rotation-sim/fuzz.sh <the fork's ProxyRotationController.java> 1 1000   # a minute; says what is wrong, by seed
tools/rotation-sim/fuzz.sh <the fork's ProxyRotationController.java> 407      # that run alone, with its whole log
```

All of this takes hours of CPU and gigabytes of memory: `ci/sim/push.sh` runs the scenarios, all deliberate bugs and 320,000
random runs on GitHub's machines, in about 20 minutes. (On 2026-12-24, 10,000 runs next to `mutate.py` froze a server with 4 GB.)

2026-12-28, the last code of the scheduler (run 52235988446, 320,000 runs, a third of them with names and bad DNS): 134 (0.04 %) end with something wrong,
and on the thin line 84 of 985,879 working proxies are called dead (0.01 %).

2026-12-24, the last commit of round 20 (run 51652622026, 320,000 runs): 0.2 % end with a wrong verdict (1.0 % on f2a6838), and on the thin line
69 of 985,913 working proxies are called dead (0.01 %; 0.8 % on f2a6838). What is left are working proxies stored as dead where an outage ended within two or three seconds of the
failure, or began and ended inside one check: no evidence tells these from dead ones. They are checked again after 15 minutes.

**The filter in Iran** (`SimFilter.java`, round 22, REVIEW R250 to R255), as it was measured from inside the country: most proxies carry a
connection for 16 to 21 exchanges, a third for one or two, a few for good, and some hang up by themselves. In a third of the random runs the
proxies are like that. The clock on the wall goes in these scenarios; it had stood still before, and what is known about a proxy never grew old.
The random runs also say how long Telegram was left with a dead proxy, or with one whose connection breaks off, though there was a better one.

**The list of chats** (`chats.sh`, `chats/SimChats.java`, rounds 21 and 22, REVIEW R236, R247 to R249, R253). Another small model: the app's own
`ChatPages` and `PageSize`; the pinned chats, asked for beside the first page; a server that sends every answer again over every new connection
until it has heard that it is there, or is not wanted any more, which is lost in the silence; and networks that cut every connection after so many
bytes, or after 32 to 45 packets of the client (Iran) with the long answers of a login beside, at once or from some moment on, or are slow, or lose
the connection now and then. In a quarter of the runs the list begins anew in the middle. Telegram without the change runs beside it, and the run
fails if that is quicker. What the model said was held against the app in the emulator, and was wrong twice: `beginAnew` in the source says how,
and until round 22 it did not know that the engine's own question every two seconds takes the receipts into the silence (`alive`).
Until round 23 all chats weighed the same, all connections of a run carried the same, and nothing was waited for beside the list: three endless
loops could not be seen (R269 to R271). Now the weights are spread as in two real accounts (half had 330 bytes or less, the heaviest 17 KB), the
archive is asked for as well, the updates of a big account come over the same connection, and the server may be as it was measured (R273: long
answers that were cut off are announced, not sent again). Its own `chats/mutate.py` puts deliberate bugs into the two classes.

```bash
tools/rotation-sim/chats.sh 60                       # every case, with 60 seeds each
tools/rotation-sim/chats.sh 60 750                   # the heaviest 100 chats of two real accounts weighed 75 KB, packed
tools/rotation-sim/chats.sh 1 480 one 16 7           # one course with its log: 480 bytes a chat, 16 KB a connection, seed 7
```

`mutate.py` puts deliberate bugs into the scheduler, the lists' controller and auto-switch, one at a time, and says which
scenarios notice. Its patterns must match the code exactly once, or it stops. It copies the sources again for every bug, so
run it from a copy of the project that nobody edits meanwhile.

2026-12-08: the code of `6302ef2` passes 18 of 18 scenarios (43 assertions). The code of `a0325f8` fails the wrong-secret
and repeated-drop scenarios (no switch) and `background-legacy-ok` (it switches away from a working proxy). These are
the same failures the emulator showed (REVIEW R112, R113). Its other failures only assert logging and checks that the
old code does not have.

2026-12-14 (round 12): the code of `6c39c2a` fails all four of the first round-12 scenarios (24 switches in 2 minutes
on a slow network; three working proxies stored as failed after a stalled network; an unstable proxy kept for good; a
switch back and forth between two proxies). The round-12 code passes 36 of 36 scenarios (90 assertions). The older
scenarios that modelled a "down" proxy now also make its own check fail: from round 12 that check, not "still
connecting", is what decides. The simulator's `SystemClock.elapsedRealtime()` now follows the simulated clock.

2026-12-14 (round 13): 45 of 45 scenarios (130 assertions), 4 of them new. Twelve deliberate bugs in round 13's new code
(no answer on a success or a final failure, an answer at the first failure, a Check Now that reuses a young result,
Undo in deletion order, the proxy in use deleted, a save counted twice or not saved, and four in the in-place rule) are
each caught by one of the new scenarios. A stub of Telegram's `Utilities.Callback` was added (the same signature).

2026-12-15 (round 16): 49 of 49 scenarios (164 assertions), 2 of them new (27 assertions). Twelve deliberate bugs in
round 16's new code (a pending, an Available or the current proxy taken; always or never out of the app; one list
counted as "elsewhere"; the list not keeping them out; the membership left, or not given back by Undo; "elsewhere"
meaning any list; the kept count; no save) are each caught. One more survived at first: a guard that could never be
true; it was removed from the code.

2026-12-16 (M5 part 1): 57 of 57 scenarios (187 assertions), 8 of them new. Twelve deliberate bugs in
`ProxyCuratorVerifier` (no login check, a failure taken as an answer and the reverse, a stale result kept, the pinned post
never read, buttons ignored, the post evidence ignored, the cache ignored, a min chat trusted, a group counted, the
verdict not saved, a check at every resume) are each caught.

2026-12-16 (M5 part 2): 64 of 64 scenarios (239 assertions), 7 of them new; 58 of them passed before as well with the
more faithful stubs. Two of the new ones failed on the code of part 1 (a channel's second username never verified; a cache
entry without the username trusted), which part 2 fixes. 37 deliberate bugs in the M5 code (17 before, 20 new: the card's
rules, the poster, the add path's evidence, Open List, and the two fixes) are each caught.

2026-12-24 (round 20): 264 of 264 scenarios (821 assertions), 199 of them new. `mutate.py`: 372 of 372 bugs caught. Some
survived at first: where a scenario was too weak it is sharper now (such as an update that comes between two rounds, not
during one), and a bug that changes nothing is named in `mutate.py` as not listed.

2026-12-28 (round 21): 306 of 306 scenarios (945 assertions), 42 of them new. `mutate.py`: 423 of 423 bugs caught (run 52235988446). Its list of chats (`chats.sh`): with
every limit into which the pinned chats and three others fit, with light and heavy chats, both engines and on eight other networks, the chats
arrive, no more is asked for at once than a connection carries, and no page of an old list is heard. tgnet's own connection may stand still in
0.3 % of the runs, where a page fills a connection to the brim. 14 of 14 deliberate bugs in `ChatPages` and `PageSize` are caught.

2026-12-28 (round 22): 341 of 341 scenarios (1023 assertions), 35 of them new. `mutate.py`: 467 of 467 bugs caught (run 52435350371). Its list of chats: in the world measured in
Iran all 400 chats come after 67 s in the median and 127 s at most (Telegram without the change: 212 and 651), with chats three times as heavy
after 153 and 241 (without: never); 19 of 19 deliberate bugs in `ChatPages`, `PageSize` and the model's idea of the native code are caught. With
the engine no list stands still where two pages of three chats would fit; tgnet's own connection may do so in about 1 % of the courses where a
connection carries less than 50 KB, and in 5 % of those in Iran with chats three times as heavy. Without the change it does in all of them.

`chats/after_a_start.py` is a rough model of the ten minutes after a start there, when the chats are on the phone already: 14 connections are lost
in the first two minutes if the long answers about stickers are held back one by one, 6 if they make way together.

2026-12-29 (round 23): 355 of 355 scenarios (1074 assertions), with `SIM_AUTO_TEST=1` (all lists are tested by themselves, as before). With `SIM_AUTO_TEST=0`, the app's
default (R258: only the open list), nine of them fail, each because it is about tests of a list that is not open. 491 deliberate bugs in `mutate.py`. The list of chats, 400
seeds a case: no course stands still, also none with tgnet's own connection, which needed a tolerance until now; 23 of 23 deliberate bugs are caught. A big account
behind the filter in Iran: all 400 chats after 24 s in the middle where the pages come beside the main connection (R273), 73 s where they do not, 660 s with Telegram's own way,
and there never in a quarter of the courses.
