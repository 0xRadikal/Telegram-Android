# Examples (SPEC v2.3)

These are local examples. Nothing was pushed anywhere. On 2026-12-06 they were generated from the first 5 entries of the live `fast/proxies.json` of 0xRadikal/Free-Telegram-Proxy, plus one made-up sponsored entry. The sponsored entry uses `203.0.113.10` from the documentation range (RFC 5737), the operator `@ExampleOperator`, and a fake secret. The path `subscription/fast.txt` is hypothetical; that file does not exist in the repo yet.

| File | What it shows |
|---|---|
| `curated-fast.example.txt` | A text list with curator meta (`profile-channel`, `profile-tested-from`, `support-url`, `profile-report-bot`, `announce`, `profile-mirror`) and one `name` per proxy (flag, country, MTProto kind, rank). |
| `curated-fast.example.json` | The same list as JSON, with the quality fields the curator reports: `uptime`, `checks`, `rtt_ms`. |
| `shared-proxy.example.txt` | A proxy as a user shares it from that list. `list`, `name` and `channel` are added, in that order (SPEC §2 rule 2: `name` and `channel` last; reordered 2026-12-16, as the app sends it). |
| `sponsored.example.txt` | v2.2: the text list plus `profile-audience`, `profile-promote-bot`, and one `#profile-featured` placement (rank 1, 2026-12-06 → 2026-12-13 UTC). |
| `sponsored.example.json` | v2.2: the same in JSON, with `audience`, `promote_bot` and one per-proxy `placement`. |
| `card-links.example.txt` | v2.6: the list links behind Proxy List posts, Telegram's proxy link starting with `list` (SPEC §3): an open URL list with `join` that carries one proxy for clients without lists (the proxy is fake), a public channel source (`list=https://t.me/Raydikalx`), a private channel via its invite (the hash is fake), the v2.5 form without a server (still read, never made, REVIEW R177), and one deliberately invalid link (an `http` list address). Up to v2.4 these were `t.me/proxylist` links, withdrawn because that username belongs to someone (REVIEW R176). |

## Checks run on these files

- **Link parsing:** every link was parsed in two emulated ways, written to match the real parsers' source (these are emulations, not the real apps):
  - an RFC 3986 split, which is how Android's `Uri` and iOS's `URLComponents` read the query;
  - Desktop's greedy regex plus a split on `&`.

  Both readings gave the same `server`, `port`, `secret` and `name`. No query contains a raw space, `#` or `+`. In the shared link, `list` decodes back to the list URL.
- **Placements:** the rank is 1–3, `from` is earlier than `until`, the placement is active now, and the featured link also appears as an ordinary entry. The JSON has at most 3 placements.
- **A mistake in my own example, found and fixed:** the first version of the sponsored examples used timestamps from **2025** (1765036800 = 2025-12-06). Under SPEC §11.3 rule 2 a client ignores placements outside `[from, until]`, so that example would not have shown at all. The bug was in the example, not in the design. It now uses 1796515200 (2026-12-06T00:00Z) to 1797120000 (2026-12-13T00:00Z), and the check above confirms the placement is active.

## Sponsored tie-break rule (SPEC §11.3, rule 5), run on sample cases

A sponsored proxy is preferred only if it is healthy (its last 2 checks passed) and its latency is at most best × 1.25 **and** at most best + 150 ms. Among several qualifying proxies, the lowest rank wins.

```
A sponsored close to best        -> sponsored-1  | sponsored (best 80 ms, band ≤ 100 ms)
B sponsored too slow             -> organic-1    | fastest (best 80 ms, no sponsored within band ≤ 100 ms)
C sponsored unhealthy            -> organic-1    | fastest (best 80 ms, no sponsored within band ≤ 100 ms)
D slow network, abs cap binds    -> organic-1    | fastest (best 700 ms, no sponsored within band ≤ 850 ms)
E two sponsored, rank wins       -> sp-rank1     | sponsored (best 100 ms, band ≤ 125 ms)
F sponsored is the fastest       -> sponsored-1  | sponsored (best 70 ms, band ≤ 88 ms)
```

## Report-a-problem fingerprint (SPEC §7.3) for the first proxy

```
identity : mtproto|melli.sincevidaokthen.co.uk|8443|||838619267a919dacbdef5e65f34a1043
start    : pl_TZvV9A2yisbui_Ue      (19 characters; allowed set A-Z a-z 0-9 _ -; limit 64)
link     : https://t.me/ConfigExBot?start=pl_TZvV9A2yisbui_Ue
```

## Proxy List post links (SPEC §3 and §12), checked

An independent reading of SPEC v2.6 §3 in Python (not the app's Java parser), run on 2026-12-21 over `card-links.example.txt`:

```
list_link=True first=list source=url valid=True name='Raydikalx Top 100' join='Raydikalx' carried=example-proxy.invalid:443
list_link=True first=list source=channel valid=True name='Raydikalx channel proxies' join=None carried=None
list_link=True first=list source=invite valid=True name='Raydikalx Premium' join=None carried=None
list_link=True first=list source=url valid=True name='Raydikalx Top 100' join=None carried=None
list_link=True first=list source=None valid=False name=None join=None carried=None
```

Every line is a proxy link that starts with `list`. Only the first is shared as https: it carries a proxy, which clients without lists open (SPEC §3, §8). The two `tg://` lines carry none, and no client opens them as a username. The fourth is the v2.5 form, https without a server: still read as a list, never made, because Android and iOS open it as the username `proxy`, a person's (REVIEW R177). The Java parser gives the same answers (`ProxyListLinkTest.cardLinksExampleFile`). The last line's list is `http`, so it is a list link whose list is invalid: the app says so instead of "invalid proxy".

## Membership loss (SPEC §12.5): reference model, run

A small model of the rules, not the app. Its purpose is to show that leaving a members-only list can never lock the user out.

```
1 left Premium while connected through p1, p1 still fine   -> keep current (stickiness; never dropped by gating)
2 left Premium, current died, open list has a healthy one  -> switch to Open/o1
3 left Premium, current died, nothing else works           -> LAST RESORT Premium/p1 (paused list) -> user can reach Telegram and rejoin
4 membership unknown (offline), current died               -> switch to Premium/p1
5 rejoined Premium, current died                           -> switch to Premium/p1
```
