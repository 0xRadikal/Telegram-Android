# Proxy Lists core (pure Java)

The platform-independent part of the Proxy Lists feature, written against [`../SPEC.md`](../SPEC.md) v2.4.
Package `org.telegram.utils.proxy.lists`: no `android.*` imports, nothing newer than what an app with minSdk 23 can use,
so the same files drop into Telegram-Android unchanged and run in plain JVM unit tests.

| Class | SPEC | Does |
|---|---|---|
| `Limits` | §2, §4, §5, §11 | All caps and constants in one place |
| `QueryParams` | §2, §8 | Query parsing with `android.net.Uri.getQueryParameter` semantics (first wins, `+` = space, query ends at `#`); encoding for senders |
| `ProxyLink` | §2, §5.3 | Classifies proxy links by **exact** path (R29), reads `name`/`channel`/`list`, gives the identity; WEB rules as in `ProxySettings` (R93); `settingsLink()` for building the app's settings as from a tapped link |
| `ProxyListLink` | §3 | list links: Telegram's proxy link with `list` and no server (v2.5, R176); the list reference (an https document, `t.me/<channel>`, `t.me/+<invite>`); the link to share; what a user pastes; list identity |
| `NameSanitizer` | §2 | Removes controls and bidi overrides, keeps ZWNJ/ZWJ, truncates without splitting flags or ZWJ sequences |
| `Base64Lite` | §4 | Base64/Base64url (java.util.Base64 needs API 26) |
| `MiniJson` | §4.2 | Strict JSON with a nesting limit (Android's org.json recurses without one) |
| `IpLiteralPolicy` | §5.2 | WHATWG "ends in a number", strict IPv4/IPv6, local/special ranges incl. NAT64 and 6to4 |
| `ListDocumentParser`, `ListDocument` | §4, §5.2 | JSON → Base64 (with fallback) → text; meta lines and headers (headers win); filters, dedupe, caps; placements |
| `ListMerger` | §5.3 | Many-to-many merge plan; a bad document changes nothing |
| `PlacementRules` | §11.3 | Active placements; the bounded sponsored tie-break |
| `FailoverPlanner` | §5.4, §5.5, §12.5 | Candidate order; paused lists as last resort (no lockout); no WEB in background |
| `CuratorBinding` | §7.2, §12.3 | Two-way binding: description at a path-segment boundary, pinned post, posted card |
| `CuratorCheck` | §7.2, §7.4 | When a list's curator is checked and checked again, and what the list shows until then |
| `ProxyListCard` | §12.1 to §12.3 | Which link in a post gets a Proxy List card, the card's title, and the evidence of who posted it |
| `ProxyFingerprint` | §7.3 | `pl_` start parameter for "Report a problem" |
| `MembershipGate` | §12.4, §12.5, §5.7 | Paused/fail-open rules; personal-URL revocation; what a share may carry |
| `ListsState`, `StateCodec` | §5.3 | What the app stores next to `proxy_list`; versioned TLV format with an identity table; corrupt or newer data decodes to null |
| `FetchPolicy` | §5.1, §5.6 | Redirect targets, refresh schedule, backoff, `Retry-After`, quick retries for user-started fetches, when mirrors may be used, network error kinds |
| `ListFetcher` | §5.1 | One HTTPS GET in plain `java.net`: manual redirects, timeouts, conditional request, body cap after decoding |
| `CheckQueue` | §5.4 | Which checks run, and in what order: failover, "Check Now", rows on screen, sweeps; in the last two the list in front and the rows that came last go first; at most 4 at once, 8 with the MTProto engine, and 4 more for failover and "Check Now", and for rows on screen where the link is quick; WEB one at a time and last; how long a result is reused |
| `CheckPace` | §5.4 | How many checks run at once: fewer on a slow link that they share, so that working proxies are not called dead |
| `CheckAnswer` | §5.4 | What a check of several questions on one connection says: the ping, how many were answered, whether the connection breaks off or lasts |
| `HostBook` | §5.4 | The addresses of proxies that have a name: who named them, which of them worked on which network, and in what order to try them; what a filter's DNS answers is dropped; saved for a day without DNS |
| `AddressRace` | §5.4 | One check of a proxy with several addresses: the next one while the last is silent |
| `DnsMessage` | §5.4 | A question for DNS over HTTPS and its answer (RFC 8484, RFC 1035) |
| `ProxyHealth` | §5.4 | Check results on wall-clock time, failure streak, "Remove unavailable", failover batches (top 8, then the rest) |

Package `org.telegram.utils.network`, for what a block breaks beside the lists (SPEC §10):

| Class | Does |
|---|---|
| `PageSize` | How many chats to ask for at once where a connection may carry only so much |
| `FileMirror` | A small file that several hosts have: the next host while the last is silent, and the copy that is kept |

## Run

```bash
./run-tests.sh
```

What it does:
- Downloads JUnit 4.13.2 and Hamcrest 1.3 once and checks their SHA-1 against Maven Central.
- Runs an **API guard** that fails the build on Java APIs the app cannot use.
- Compiles with `-Xlint:all -Werror` and runs the suite.

Result on 2026-12-07: **115 tests, all passing** (JDK 17.0.21). In the fork's Gradle CI: 80 in run 47677776618, then 102 in run 47884426930.
Result on 2026-12-14 (round 12): **128 tests, all passing**, the same in the fork's Gradle CI (run 49177738063).
Result on 2026-12-15 (round 16): **131 tests, all passing** (3 new in round 15 for the check queue; round 16 changed one).
Result on 2026-12-16 (M5 part 1): **137 tests, all passing** (`CuratorCheckTest`, and the reason of a curator's verdict).
Result on 2026-12-16 (M5 part 2): **143 tests, all passing** (`ProxyListCardTest`: which link a card is for, its title, the
poster's evidence, and `CuratorCheck.notePostedBy`); the same in the fork's Gradle CI (build 49744520235).
Result on 2026-12-20 (R176, list links on Telegram's proxy link): **148 tests, all passing** (`ProxyListLinkTest` rewritten:
11 tests for the new grammar, the list references, sharing and pasting, and the withdrawn `t.me/proxylist` form).
Result on 2026-12-21 (R177 to R180, a list link that carries one of its proxies): **155 tests, all passing**.
Result on 2026-12-24 (round 20, the network lab): **222 tests, all passing**, the same in the fork's Gradle CI
(build 51652618217). New are the limit on a whole download and stopping one (`ListFetcherTest`, `FetchPolicyTest`), how
many checks a link can carry, also one that was quick a moment ago (`CheckPaceTest`), and what the queue asks first, when
rows on screen get places of their own, when a second try goes and how long it waits (`CheckQueueTest`), names that show nothing (`NameSanitizerTest`), and
documents, links and stored states damaged at random, thousands of them and always the same ones (`HostileInputTest`).
Result on 2026-12-28 (round 21, the connection itself): **271 tests, all passing**, the same in the fork's Gradle CI (build
52235950620, which runs the package `org.telegram.utils.network` as well). New are the addresses of a name: which one first, on which network, and one after the other (`HostBookTest`,
`AddressRaceTest`), DNS over HTTPS (`DnsMessageTest`), a file from Telegram's other sites (`FileMirrorTest`), and how large a
page of chats may be where connections are cut (`PageSizeTest`); the last two are in the package `org.telegram.utils.network`.

Result on 2026-12-28 (round 22, connections that break off): **287 tests, all passing**, the same in the fork's Gradle CI. New are what a check
of several questions says (`CheckAnswerTest`), silent checks that hold up nobody, and only on a link that stays quick (`CheckQueueTest`,
`CheckPaceTest`), and pages of chats that are Telegram's own unless a connection has ended in the middle of one (`PageSizeTest`, rewritten).

```bash
python3 -I tools/mutate.py
```

This applies 343 deliberate bugs (2026-12-28), one at a time. Each one must make a test fail. A mutation whose pattern no longer
matches the source is reported as NOT APPLIED and fails the run: that rule was not checked, so it is a harness problem.
- It first runs an unmutated baseline, because a failing baseline would make every "kill" meaningless.
- Result on 2026-12-07: **44 / 44 killed**, each by the tests that name the broken rule.
- Result on 2026-12-14: **50 / 50 killed** (5 new for round 12: the screens' 15-minute reuse, a running check's priority, a pinned
  proxy staying in its list, deleted proxies staying out, and their saving).
- Result on 2026-12-15: **57 / 57 killed** (4 new for round 15's check queue; 3 new for round 16's "Remove unavailable": the
  current proxy removable, and the threshold at 2 or 0 stored failures instead of 1).
- Result on 2026-12-16: **64 / 64 killed** (7 new for M5's curator check: a verdict shown for another channel or URL, a failed
  check waiting a day, a failure revoking the verdict, verifiedAt moved by "not verified", the order of the reasons, and the
  check time not saved).
- Result on 2026-12-16 (M5 part 2): **76 / 76 killed** (12 new for the Proxy List card: a card for any list link, a link
  without its scheme dropped, the cheap "proxylist" test made case-sensitive or blind to the text's end, the title ignoring
  the name, an IPv6 host cut, the main username taken as evidence, invalid or duplicate usernames kept, a list's own
  evidence replaced, new evidence not checked at once, and the same evidence in other letters counted again).
- Result on 2026-12-20 (R176): **93 / 93 killed** (18 new for the list link: a server or `host` not seen, an empty server
  taken for one, lists on the socks path, a link without `list`, a t.me address read as a document, an invite hash not
  checked, joinchat or the web preview not read, a trailing slash kept, name before join, an invite written without its
  `+`, the share link written as `t.me/proxylist` again, a pasted proxy's or `http://` address ignored, `ofUrl` taking a
  channel, `join` on a channel, and a proxy keeping a t.me list; one obsolete mutation removed).
- Result on 2026-12-21 (R177 to R180): **108 / 108 killed** (17 new).
- Result on 2026-12-24 (round 20): **248 of 248 killed** (140 new). Run it from a copy of `core` and `examples` that nobody edits
  meanwhile: it copies the sources again for every bug.
- Result on 2026-12-28 (round 21): **311 of 311 killed** (63 more; run 52235988446 of `ci/sim`).

## Into Telegram-Android

1. Copy `src/main/java/org/telegram/utils/proxy/lists/` to `TMessagesProj/src/main/java/org/telegram/utils/proxy/lists/`.
2. Copy `src/test/java/org/telegram/utils/proxy/lists/` to `TMessagesProj/src/test/java/org/telegram/utils/proxy/lists/`. The module already has `testImplementation 'junit:junit:4.13.2'`.
3. Give the tests their example files. Either point the system property `examples.dir` at a copy of `../examples`, or move the five example files into `TMessagesProj/src/test/resources/` and load them from the classpath.
4. Run the tests with `./gradlew :TMessagesProj:testDebugUnitTest --tests 'org.telegram.utils.proxy.lists.*' --tests 'org.telegram.utils.network.*'`.

`../ci/stage-into-fork.sh <fork> --core` does steps 1 to 3. The Android adapter (storage, controller, UI) is in [`../android/`](../android/) and is described in [`../IMPLEMENTATION.md`](../IMPLEMENTATION.md) §5.
