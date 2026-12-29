#!/usr/bin/env python3
"""The app logged in to the mock account (api.py), on networks of choice, behind the mock's own MTProxies. Uses the helpers of drive.py.
SCENARIOS: recovers (a proxy that is silent for a while: how soon is Telegram back?), autotest (which proxies are tested by themselves, by the user's choice), verdict (what Check Now says of ten kinds of proxies, against what Telegram gets through them), chats (the list of chats on every network, with both engines), state (what the app says about a proxy that takes connections and
passes nothing on), names (proxies with a name on networks as in Iran: blocked addresses, DNS that lies, secure DNS that is blocked),
miniapp (how long a mini app takes to open where telegram.org, which has its script, is blocked and its own site is not),
newinstall (the first start after the installation, where Telegram is blocked: no key, no account, six proxies, the last two work),
firstlist (the same, and the user opens the link of a list, list.txt: twelve proxies, the fifth and the ninth work),
dnsmenu (the DNS row of the proxy screen, its menu, a server of the user's own, and one that is silent),
reset (Telegram throws the list of chats away and begins anew, as after a long absence: how many are there then?),
leaves (auto-switch is on; the proxy in use is the fastest, and lets through 16 KB of every connection, or drops it after a few seconds),
update (this version is installed over an older one, BASELINE_RUN_ID, in which none or a part of the chats had arrived),
closed (the app is closed while its chats arrive, after the login or after a reset, and started again: do the others come by themselves?),
gap (the server says differenceTooLong while a page of chats is on its way, and that page comes last: is any chat missing then?),
stuck (the same differenceTooLong where every connection is cut, CASES=cut16k: does the list ever come? MOCK_WEIGHT=2: chats twice as heavy),
silence (the answers come later and later, up to ten or twenty seconds, then the connection falls silent and something is asked for: how long until there is another?),
folders (a login with folders and pins from far below: do the tabs, the pins and all chats come? MOCK_FOLDERS=1; MOCK_NEWS=163,871: messages in two pinned chats before their list),
deadone (a new list, the proxy in use is dead, and every connection through the others is cut: how long after the first answer is it left?).
CASES: names of networks for `chats` (default all), ENGINES: rust,classic."""
import base64
import contextlib
import http.server
import json
import os
import re
import sqlite3
import struct
import subprocess
import sys
import threading
import time
import traceback
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
import drive as d  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
API = 'http://127.0.0.1:9501'
MOCK = ['127.0.0.1', 9443]
PINNED = [2, 57, 163, 412, 871]              # as in api.py
# Addresses of TEST-NET-3: the lab leads them to the mock's doors.
GOOD = ('203.0.113.11', 443, 'dd000102030405060708090a0b0c0d0e0f')
TLS = ('203.0.113.12', 443, 'ee000102030405060708090a0b0c0d0e0f7777772e6d6963726f736f66742e636f6d')
DOORS = {GOOD[0]: ['127.0.0.1', 7101], TLS[0]: ['127.0.0.1', 7102]}


def api(path):
    with urllib.request.urlopen(API + path, timeout=20) as r:
        return json.load(r)


def profile(name, proxy_spec=None, direct_spec=None, shared=None, flap=None):
    """Telegram's addresses lead to the mock (as `direct_spec` says), the proxies' to its doors (as `proxy_spec` says); nothing else goes out."""
    rules = [{'id': 'proxy ' + h, 'hosts': [h], 'action': 'direct', 'to': to, **(proxy_spec or {})} for h, to in DOORS.items()]
    rules.append({'id': 'telegram', 'cidr': ['telegram'], 'action': 'direct', 'to': MOCK, **(direct_spec or {})})
    p = {'name': name, 'rules': rules, 'default': {'action': 'refuse'}}
    if shared:
        p['shared'] = shared
    if flap:
        p['flap'] = flap
    return p


# The networks. bytes per second; EDGE and GPRS as in the lab's other scenarios. A page of 100 chats weighs about 48 KB, a chat's picture 8 KB.
GPRS = {'down_bps': 5000, 'up_bps': 2500}
EDGE = {'down_bps': 15000, 'up_bps': 7500}
CASES = {
    'direct': (None, profile('direct')),
    'proxy': (GOOD, profile('proxy', {'delay_ms': 60})),
    'faketls': (TLS, profile('faketls', {'delay_ms': 60})),
    'far': (GOOD, profile('far', {'delay_ms': 400, 'jitter_ms': 150})),
    'edge': (GOOD, profile('edge', {'delay_ms': 250}, shared=EDGE)),
    'gprs': (GOOD, profile('gprs', {'delay_ms': 400}, shared=GPRS)),
    'dies': (GOOD, profile('dies', {'delay_ms': 100, 'die_after_s': [4, 12]})),
    'edge_dies': (GOOD, profile('edge_dies', {'delay_ms': 250, 'die_after_s': [5, 15]}, shared=EDGE)),
    'cut40k': (GOOD, profile('cut40k', {'delay_ms': 80, 'stop_down': {'bytes': 40000, 'how': 'silent'}})),
    'cut24k': (GOOD, profile('cut24k', {'delay_ms': 80, 'stop_down': {'bytes': 24000, 'how': 'silent'}})),
    'cut8k': (GOOD, profile('cut8k', {'delay_ms': 80, 'stop_down': {'bytes': 8000, 'how': 'silent'}})),
    'cut16k': (GOOD, profile('cut16k', {'delay_ms': 80, 'stop_down': {'bytes': 16000, 'how': 'silent'}})),
    # Both at once, a slow link and connections that fall silent: how soon is a silence noticed there? (round 22, private run p66)
    'cut40k_edge': (GOOD, profile('cut40k_edge', {'delay_ms': 250, 'stop_down': {'bytes': 40000, 'how': 'silent'}}, shared=EDGE)),
    'cut40k_weak': (GOOD, profile('cut40k_weak', {'delay_ms': 200, 'stop_down': {'bytes': 40000, 'how': 'silent'}}, shared={'down_bps': 40000, 'up_bps': 15000})),
    'flap': (GOOD, profile('flap', {'delay_ms': 80}, flap={'up_s': 12, 'down_s': 6})),
    'silent': (GOOD, profile('silent', {'action': 'blackhole'})),
    # The filter in Iran (REVIEW round 22): 32 to 45 packets of the client, its pure ACKs included. With MOCK_UPDATES=5,700 what a big account has there (private run p116).
    'filter': (GOOD, profile('filter', {'delay_ms': 150, 'count': {'packets': [32, 45]}})),
}


def fresh(engine, proxy, name, proxies=None):
    """The app as after a new installation that is logged in already: no chats stored, no keys."""
    d.shell(f'am force-stop {d.PKG}')
    time.sleep(1)
    d.shell(f"run-as {d.PKG} sh -c 'rm -rf files databases shared_prefs cache no_backup; mkdir -p files shared_prefs'")
    user = subprocess.run([sys.executable, '-I', os.path.join(HERE, 'api.py'), 'prefs'], capture_output=True).stdout
    d.push_prefs('userconfing', user)
    main = ["<?xml version='1.0' encoding='utf-8' standalone='yes' ?>", '<map>', '<boolean name="android_mtproto_engine" value="%s" />' % ('true' if engine == 'rust' else 'false')]
    if proxy:
        main += ['<string name="proxy_ip">%s</string>' % proxy[0], '<int name="proxy_port" value="%d" />' % proxy[1], '<string name="proxy_secret">%s</string>' % proxy[2],
                 '<int name="proxy_type" value="1" />', '<boolean name="proxy_enabled" value="true" />']
    if proxies:
        main += ['<string name="proxy_list">%s</string>' % proxy_list(proxies)]
    d.push_prefs('mainconfig', ('\n'.join(main + ['</map>']) + '\n').encode())
    listed = d.shell(f"run-as {d.PKG} ls -la shared_prefs").strip()
    d.log(name, 'prefs:', listed.replace('\n', ' | ')[:300])


def stored():
    """What the app has in its database: chats, those pinned, and whether it knows that there are no more."""
    path = os.path.join(d.OUT, 'cache4.db')
    for part in ('', '-wal', '-shm'):
        b = d.adb('exec-out', f'run-as {d.PKG} cat files/cache4.db{part}', timeout=60).stdout
        with open(path + part, 'wb') as f:
            f.write(b)
    try:
        c = sqlite3.connect(path)
        n = c.execute('select count(*) from dialogs').fetchone()[0]
        p = c.execute('select count(*) from dialogs where pinned > 0').fetchone()[0]
        # The mock's chats are numbered by date: whichever is missing before the last one that is there, but for those pinned further down, is a hole.
        there = {r[0] - 6000000000 for r in c.execute('select did from dialogs')}
        plain = {i for i in there if 0 <= i < 100000 and i not in PINNED}
        holes = [i for i in range(max(plain) + 1) if i not in there and i not in PINNED] if plain else []
        c.close()
        return {'chats': n, 'pinned': p, **({'holes': len(holes), 'from': holes[0], 'to': holes[-1]} if holes else {})}
    except sqlite3.Error as e:
        return {'error': str(e)}
    finally:
        for part in ('', '-wal', '-shm'):
            if os.path.exists(path + part):
                os.remove(path + part)


def title():
    t = d.ui_texts(d.ui_nodes())
    return [x for x in t if re.search(r'Connecting|Updating|Waiting|Telegram|Chats', x)][:4], t[:14]


def silences(conns):
    """How long the app kept each connection after the lab had cut it, in seconds, in the order of the cuts; None: until the end of the case."""
    cut = sorted((c for c in conns if c.get('cut_ms') is not None and (c.get('down') or 0) >= 8000), key=lambda c: c['t0'] + c['cut_ms'])
    return [round((c['client_end_ms'] - c['cut_ms']) / 1000, 1) if c.get('client_end_ms') is not None else None for c in cut][:60]


def chats_case(lc, net, engine, seconds):
    name = f'{net}-{engine}'
    proxy, prof = CASES[net]
    d.netlab('/profile', prof)
    d.netlab('/kill', {})
    fresh(engine, proxy, name)
    n0 = api('/health')['calls']
    since = d.netlab('/log?since=0')['next'] - 1
    t0 = d.device_ms()
    d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
    said, pages, shot = [], [], False
    end = time.time() + seconds
    while time.time() < end:
        time.sleep(2)
        pages = [(t - t0, int(re.search(r'count (\d+)', l).group(1))) for t, l in lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')]
        if not said or time.time() - said[-1][0] > 15:
            said.append((time.time(), title()[0]))
        if not shot and sum(n for _, n in pages) >= 100:
            d.screenshot(f'{name}-first')
            shot = True
        if sum(n for _, n in pages) >= 400:
            break
    time.sleep(3)
    d.screenshot(f'{name}-end')
    calls = [c for c in api('/calls?since=%d' % n0)]
    asked = [(c['t'], c.get('offset_id'), c.get('rows')) for c in calls if c['call'] == 'TL_messages_getDialogs' and c.get('folder') != 1]
    fails = [l[-150:] for _, l in lc.lines_since(t0, r'account0: engine request \d+ token \d+ - \S+ failed') if 'MOCK' not in l]
    states = [(t - t0, re.search(r'state (\d) -> (\d)', l).group(2)) for t, l in lc.lines_since(t0, r'account0: .*connection state \d -> \d')]
    conns, _ = d.lab_since(since)
    via = [c for c in conns if c.get('host') in DOORS or d.in_telegram(c.get('host'))]
    ended = {}
    for c in via:
        ended[c.get('end')] = ended.get(c.get('end'), 0) + 1
    db = stored()
    total, first, four = 0, None, None
    for t, n in pages:
        total += n
        first = first if first is not None or total < 100 else t
        four = four if four is not None or total < 400 else t
    ran = d.adb('shell', f'pidof {d.PKG}').stdout.strip() != b''
    # With heavy chats and 16 KB a connection, 400 take more than the time there is. They must not stand still, that is what counts.
    last = pages[-1][0] if pages else None
    moving = last is not None and d.device_ms() - t0 - last <= 60_000
    d.step('chats', net=net, engine=engine, ok=total >= 400 or (net.startswith('cut') and moving), last_page_s=last and round(last / 1000, 1), first100_s=first and round(first / 1000, 1), all400_s=four and round(four / 1000, 1), chats=total,
           pages=len(pages), asked=len(asked), stored=db, connections=len(via), ended=ended, engine_failures=fails[:4], titles=[x[1] for x in said][:8],
           states=states[:14], alive=ran, silences=silences(via))
    d.RESULTS.setdefault('calls', {})[name] = sorted({c['call'] + (' ' + c['error'][:4] if c.get('error') else '') for c in calls})
    d.save_results()
    return total


def open_settings():
    """The tab at the bottom: its text has no size in the dump. The launcher's "isn't responding" would swallow the tap (run 52385589932)."""
    for _ in range(5):
        if not d.dismiss_foreign_anr(d.ui_nodes()):
            break
        time.sleep(2)
    w, h = d.SCREEN
    d.shell(f'input tap {int(w * 0.597)} {int(h * 0.9)}')
    time.sleep(2)


def open_proxies():
    """Settings, Data and Storage, Proxy Settings. True if the screen is there."""
    open_settings()
    for label in ('Data and Storage', 'Proxy Settings'):
        for _ in range(6):
            nodes = d.ui_nodes()
            n = d.find(nodes, label, exact=True) or d.find(nodes, label)
            if n:
                d.tap_timed(n)
                time.sleep(1.5)
                break
            d.swipe_up()
            time.sleep(1)
        else:
            d.log('not found:', label, d.ui_texts(d.ui_nodes())[:30])
            return False
    return True


def scenario_state(lc, engines):
    """A proxy whose port is open, and nothing comes back (what a filter leaves of one, or a dead server's firewall)."""
    for e in engines:
        name = 'silent-' + e
        proxy, prof = CASES['silent']
        d.netlab('/profile', prof)
        d.netlab('/kill', {})
        fresh(e, proxy, name)
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        head = []
        while d.device_ms() - t0 < 70_000:
            head.append(((d.device_ms() - t0) // 1000, (title()[0] or ['?'])[0]))
            time.sleep(1)
        d.screenshot(name + '-chats')
        rows = []
        if open_proxies():
            for i in range(14):
                texts = d.ui_texts(d.ui_nodes())
                rows.append(next((x for x in texts if re.search(r'^(Connected|Connecting|Unavailable|Checking|Available)', x)), '?'))
                if i in (1, 6, 12):
                    d.screenshot(f'{name}-row-{i}')
                time.sleep(1)
        states = [(t - t0, re.search(r'state (\d) -> (\d)', l).group(2)) for t, l in lc.lines_since(t0, r'account0: .*connection state \d -> \d')]
        end = d.device_ms() - t0
        up = sum((states[i + 1][0] if i + 1 < len(states) else end) - t for i, (t, s) in enumerate(states) if s == '3')
        lied = sum(1 for _, x in head if x == 'Telegram')
        d.step('state', engine=e, ok=lied <= 1 and up == 0, readings=len(head), said_telegram=lied, head=head[:40], rows=rows,
               connected_ms=up, of_ms=end, times_connected=sum(1 for _, s in states if s == '3'))


DOH = ['162.159.36.1', '45.11.45.11', '1.1.1.1', '1.0.0.1', '8.8.8.8', '8.8.4.4']
LIE = '10.10.34.35'
BLOCKED = ['192.0.2.1', '192.0.2.2', '192.0.2.3']
KNOWN = 'x.203.0.113.11.nip.io'           # a public service: the name has the address that it contains, for every DNS


def scenario_names(lc, engines, seconds):
    good = profile('x', {'delay_ms': 60})['rules']
    silent = {'id': 'blocked', 'hosts': BLOCKED + [LIE], 'action': 'hang'}
    doh_open, doh_shut = {'id': 'doh', 'hosts': DOH, 'action': 'direct'}, {'id': 'doh', 'hosts': DOH, 'action': 'hang'}
    refuse = {'action': 'refuse'}
    cases = {
        # one address of four gets through, as on TCI
        'one-of-four': ('four.lab.example', {'rules': [silent, doh_shut] + good, 'dns': [{'name': r'four\.lab\.example', 'action': 'poison', 'ip': BLOCKED + [GOOD[0]]}]}),
        # the phone's DNS names the filter's server; 1.1.1.1 is open
        'dns-lies': (KNOWN, {'rules': [silent, doh_open] + good, 'dns': [{'name': r'.*nip\.io', 'action': 'poison', 'ip': LIE}]}),
        # the phone's DNS tells the truth, no secure server gets through, as on Rightel
        'doh-blocked': (KNOWN, {'rules': [silent, doh_shut] + good, 'dns': []}),
    }
    for case, (host, prof) in cases.items():
        for e in engines:
            name = f'{case}-{e}'
            if host == KNOWN:                    # a name of its own: Android keeps the last case's lie for a minute (run 51711426796)
                host_now = f'{case}-{e}-{int(time.time())}' + KNOWN[1:]
            else:
                host_now = host
            d.netlab('/profile', {'name': name, 'default': refuse, **prof})
            d.netlab('/kill', {})
            fresh(e, (host_now, GOOD[1], GOOD[2]), name)
            since = d.netlab('/log?since=0')['next'] - 1
            t0 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            first = None
            end = time.time() + seconds
            while time.time() < end and first is None:
                time.sleep(1.5)
                got = lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')
                first = got[0][0] - t0 if got else None
            d.screenshot(name)
            conns, _ = d.lab_since(since)
            tried = {}
            for c in conns:
                if c.get('host') in BLOCKED + [LIE, GOOD[0]] + DOH:
                    tried[c['host']] = tried.get(c['host'], 0) + 1
            said = [l.split('proxy names: ', 1)[1][:110] for _, l in lc.lines_since(t0, r'proxy names: ')]
            d.step('names', case=case, engine=e, ok=first is not None, first_chats_s=first and round(first / 1000, 1), tried=tried, log=said[:12])


PAGE = b"""<!doctype html><html><head><meta name="viewport" content="width=device-width">
<script src="https://telegram.org/js/telegram-web-app.js?65"></script></head><body style="font:32px sans-serif;padding:40px">
<div id="x"></div><script>
var w = window.Telegram && window.Telegram.WebApp;
document.getElementById('x').textContent = w ? 'MINI APP READY, script ' + w.version : 'NO SCRIPT: this mini app does not work';
fetch('/done?ok=' + (w ? 1 : 0));
if (w) { w.ready(); w.expand(); }
</script></body></html>"""


class Site(http.server.BaseHTTPRequestHandler):
    """The mini app's own site."""
    hits = []

    def do_GET(self):  # noqa: N802
        Site.hits.append((time.time(), self.path))
        body = PAGE if self.path.startswith('/app.html') else b'ok'
        self.send_response(200)
        self.send_header('Content-Type', 'text/html' if body is PAGE else 'text/plain')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):
        pass


def open_mini_app(name, limit=170):
    """(s until the page is asked for, s until its script has run, whether it had telegram-web-app.js)"""
    w, h = d.SCREEN
    del Site.hits[:]
    t0 = time.time()
    d.shell(f'input tap {int(w * 0.925)} {int(h * 0.2415)}')      # OPEN, in the first row
    page = done = ok = None
    asked = False
    tapped = t0
    began = t0
    while time.time() - began < limit and done is None:
        time.sleep(0.5)
        for t, path in list(Site.hits):
            if path.startswith('/app.html') and page is None:
                page = t - t0
            if path.startswith('/done') and done is None:
                done, ok = t - t0, path.endswith('=1')
        if page is None and not asked and time.time() - t0 > 4:
            asked = True                                         # "you are about to open a mini app"
            nodes = d.ui_nodes()
            d.screenshot(name + '-asked')
            for label in ('Open', 'Continue', 'Launch', 'Start', 'OK'):
                n = d.find(nodes, label, exact=True)
                if n:
                    d.tap_timed(n)
                    break
        if page is None and time.time() - tapped > 7:            # a busy app loses the first tap after its start
            tapped = t0 = time.time()
            d.shell(f'input tap {int(w * 0.925)} {int(h * 0.2415)}')
    time.sleep(2)
    d.screenshot(name)
    d.shell(f'input tap {int(w * 0.07)} {int(h * 0.095)}')        # its cross: "back" is the page's
    time.sleep(2.5)
    return page and round(page, 1), done and round(done, 1), ok


def scenario_miniapp(lc, engines):
    server = http.server.ThreadingHTTPServer(('127.0.0.1', 7103), Site)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    good = profile('x', {'delay_ms': 60})['rules']
    site = {'id': 'site', 'hosts': ['203.0.113.50'], 'action': 'direct', 'to': ['127.0.0.1', 7103]}
    org, others = r'(.*\.)?telegram\.org', r'(fragment\.com|telega\.one)'
    web = {'id': 'web', 'hosts': ['149.154.167.99', '95.161.64.100'], 'action': 'direct'}      # telegram.org, telega.one: not the mock's
    # What is blocked comes first: the true address of fragment.com is good for five minutes, and Android keeps it (run 51713730586).
    cases = {
        'all-silent': ([], [{'name': org, 'action': 'poison', 'ip': LIE}, {'name': others, 'action': 'poison', 'ip': LIE}]),
        'fragment-silent': ([web], [{'name': org, 'action': 'poison', 'ip': LIE}, {'name': r'fragment\.com', 'action': 'poison', 'ip': LIE}]),
        'org-silent': ([], [{'name': org, 'action': 'poison', 'ip': LIE}]),
        'org-reset': ([{'id': 'sni', 'sni': [org], 'action': 'refuse'}, web], []),
        'open': ([web], []),
    }
    for case, (rules, dns) in cases.items():
        name = 'miniapp-' + case
        d.shell(f'am force-stop {d.PKG}')
        time.sleep(65)                       # Android keeps what DNS said in the last case for a minute
        d.netlab('/profile', {'name': name, 'default': {'action': 'direct'}, 'dns': dns,
                              'rules': [site, {'id': 'lie', 'hosts': [LIE], 'action': 'hang'}] + rules + good})
        d.netlab('/kill', {})
        fresh(engines[0], GOOD, name)
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        end = time.time() + 60
        while time.time() < end and not lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+'):
            time.sleep(1)
        time.sleep(4)
        first, second = open_mini_app(name + '-1'), open_mini_app(name + '-2')
        said = [l.split('mini app script: ', 1)[1][:110] for _, l in lc.lines_since(t0, r'mini app script: ')]
        d.step('miniapp', case=case, ok=bool(first[2]), first=first, second=second, log=said[:8])


# tgnet's own connection does not log its state. An object is an answer with a key: a message may be a part of the making of one.
UP = r'account0: .*connection state \d -> 3|account0, dc\d+, type 1\) received object'


def proxy_list(proxies):
    """The app's own format (SharedConfig.saveProxyList, schema 3): the last proxy first."""
    def text(x):
        b = x.encode()
        h = bytes([len(b)]) if len(b) < 254 else b'\xfe' + struct.pack('<I', len(b))[:3]
        return h + b + b'\0' * (-len(h + b) % 4)
    r = struct.pack('<i', -1) + b'\x03' + struct.pack('<i', len(proxies))
    for host, port, secret in reversed(proxies):
        r += text(host) + struct.pack('<i', port) + text('') + text('') + text(secret) + struct.pack('<qqi', 0, 0, 1)
    return base64.b64encode(r).decode()


def scenario_newinstall(lc, engines, seconds):
    dead = [('203.0.113.%d' % (100 + i), 443, GOOD[2]) for i in range(1, 5)]
    proxies = dead + [GOOD, TLS]
    good = [r for r in profile('x', {'delay_ms': 60})['rules'] if r['id'] != 'telegram']
    rules = [{'id': 'dead', 'hosts': [p[0] for p in dead], 'action': 'hang'}, {'id': 'telegram', 'cidr': ['telegram'], 'action': 'hang'}] + good
    for e in engines:
        name = 'newinstall-' + e
        d.netlab('/profile', {'name': name, 'default': {'action': 'refuse'}, 'rules': rules, 'dns': [{'name': '.*', 'action': 'nxdomain'}]})
        d.netlab('/kill', {})
        d.shell(f'am force-stop {d.PKG}')
        time.sleep(1)
        d.shell(f"run-as {d.PKG} sh -c 'rm -rf files databases shared_prefs cache no_backup; mkdir -p files shared_prefs'")
        head = ["<?xml version='1.0' encoding='utf-8' standalone='yes' ?>", '<map>']
        d.push_prefs('userconfing', ('\n'.join(head + ['<boolean name="proxyRotationEnabled" value="true" />', '<int name="proxyRotationTimeout" value="0" />', '</map>']) + '\n').encode())
        d.push_prefs('mainconfig', ('\n'.join(head + [
            '<boolean name="android_mtproto_engine" value="%s" />' % ('true' if e == 'rust' else 'false'),
            '<string name="proxy_ip">%s</string>' % dead[0][0], '<int name="proxy_port" value="443" />', '<string name="proxy_secret">%s</string>' % dead[0][2],
            '<int name="proxy_type" value="1" />', '<boolean name="proxy_enabled" value="true" />', '<string name="proxy_list">%s</string>' % proxy_list(proxies), '</map>']) + '\n').encode())
        since = d.netlab('/log?since=0')['next'] - 1
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        first = None
        end = time.time() + seconds
        while time.time() < end and first is None:
            time.sleep(1.5)
            got = lc.lines_since(t0, UP)
            first = got[0][0] - t0 if got else None
        time.sleep(3)
        d.screenshot(name)
        conns, _ = d.lab_since(since)
        tried = {}
        for c in conns:
            if c.get('host') in [p[0] for p in proxies]:
                tried[c['host']] = tried.get(c['host'], 0) + 1
        said = [l.split('proxy lists: ', 1)[1][:90] for _, l in lc.lines_since(t0, r'proxy lists: ')]
        keys = [l.split('account0: ', 1)[1][:90] for _, l in lc.lines_since(t0, r'account0: engine (proxy check|made the permanent key)')]
        d.step('newinstall', engine=e, ok=first is not None, connected_s=first and round(first / 1000, 1), tried=tried,
               checks_answered=sum(' ms' in x for x in keys), engine_log=keys[:14], log=said[:24])


def scenario_dnsmenu(lc, engines):
    name = 'dnsmenu'
    host = 'menu-%d.203.0.113.11.nip.io' % int(time.time())
    good = profile('x', {'delay_ms': 60})['rules']
    d.netlab('/profile', {'name': name, 'default': {'action': 'direct'}, 'rules': [{'id': 'silent', 'hosts': ['192.0.2.77'], 'action': 'hang'}] + good, 'dns': []})
    d.netlab('/kill', {})
    fresh(engines[0], (host, GOOD[1], GOOD[2]), name)
    head = ["<?xml version='1.0' encoding='utf-8' standalone='yes' ?>", '<map>']
    d.push_prefs('mainconfig', ('\n'.join(head + [
        '<boolean name="android_mtproto_engine" value="%s" />' % ('true' if engines[0] == 'rust' else 'false'),
        '<string name="proxy_ip">%s</string>' % host, '<int name="proxy_port" value="443" />', '<string name="proxy_secret">%s</string>' % GOOD[2],
        '<int name="proxy_type" value="1" />', '<boolean name="proxy_enabled" value="true" />',
        '<string name="proxy_list">%s</string>' % proxy_list([(host, GOOD[1], GOOD[2]), TLS]), '</map>']) + '\n').encode())
    d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
    time.sleep(12)
    r = {'page': open_proxies()}
    time.sleep(2)
    d.screenshot(name + '-1-page')

    def value():
        t = next((x for x in d.ui_texts(d.ui_nodes()) if x.startswith('DNS')), None)
        return t and t.replace('\n', ' | ')

    def saved():
        x = d.read_prefs()[1]
        return d.pref(x, 'int', 'proxy_dns'), d.pref(x, 'string', 'proxy_dns_server')
    r['row'] = value()
    if d.tap_label('DNS', attempts=2) is not None:
        time.sleep(1.2)
        d.screenshot(name + '-2-menu')
        r['menu'] = [x for x in d.ui_texts(d.ui_nodes()) if re.search(r'Automatic|Network|Cloudflare|Google|Custom|addresses', x)]
        d.tap_label('Cloudflare', attempts=2, exact=True)
        time.sleep(1.5)
        r['cloudflare'] = [value(), saved()]

    def custom(text, shot):
        d.tap_label('DNS', attempts=2)
        time.sleep(1.2)
        d.tap_label('Custom…', 'dns.google', attempts=2)
        time.sleep(1.5)
        d.shell('input keycombination 113 29 && input keyevent 67')  # all of it, and away
        d.shell("input text '%s'" % text)
        time.sleep(1)
        d.screenshot(shot + '-typed')
        d.tap_label('Done', attempts=2, exact=True)
        time.sleep(6)
        d.screenshot(shot + '-done')
        return [x for x in d.ui_texts(d.ui_nodes()) if re.search(r'answer|Use Anyway|DNS', x)][:6]
    r['own'] = [custom('dns.google', name + '-3-own'), value(), saved()]
    r['silent'] = [custom('192.0.2.77', name + '-4-silent'), saved()]
    d.tap_label('Cancel', attempts=1, exact=True)
    time.sleep(1)
    d.shell('input keyevent 4')
    time.sleep(1)
    r['after_cancel'] = saved()
    d.step('dnsmenu', ok=r['row'] is not None and r.get('cloudflare', [0, [0]])[1][0] == '2' and r['own'][2][0] == '4', **r)


# Round 23, the owner: "some Unavailable proxies connect, and work well, and however often I check one it says No answer". Kinds of proxies, by
# what the network does to them. `silent_of`, `at_most`, `syn_ms`: netlab.py.
KINDS = {
    'quick': {},
    'port-3s': {'syn_ms': 3200},                                 # two of its first packets are lost, and the phone sends them again
    'port-7s': {'syn_ms': 7200},                                 # three of them
    'far': {'syn_ms': 2600, 'delay_ms': 1300},                   # 2.6 s there and back
    'first-silent': {'silent_of': [1, 2]},                       # of two connections the first says nothing
    'two-silent': {'silent_of': [2, 3]},
    'only-one': {'at_most': 1},                                  # one connection at a time
    'few-answers': {'stop_down': {'bytes': 1500, 'how': 'silent'}},
    'dead': {'action': 'hang'},
}
# Proxies with a name that the phone's DNS lies about: what secure DNS does
NAMED = {
    'lie': [],                                                   # its servers that are silent
    'lie-late': DOH[:2],
    'lie-lost': DOH,                                             # all of them, but only while the screen's own checks run
}


def row_of(title):
    """The proxy's row, where a finger can reach it."""
    for again in range(2):
        for _ in range(5):
            nodes = d.ui_nodes()
            n = next((x for x in nodes if (x['text'] or '').strip() == title and d.SCREEN[1] * .2 < x['b'][1] < d.SCREEN[1] - 200), None)
            if n:
                return nodes, n
            d.swipe_up()
        d.page_to_top()
    return nodes, None


def there(title):
    """The proxy's row, also where the page was left by mistake (lab run lab806: a long press that opened no menu, and the "back" after it): the app starts again, and its proxy page is opened."""
    nodes, n = row_of(title)
    if not n:
        d.log('not on the page:', title, d.ui_texts(nodes)[:12])
        d.shell(f'am force-stop {d.PKG}')
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        time.sleep(6)
        open_proxies()
        time.sleep(4)
        nodes, n = row_of(title)
    return nodes, n


def check_now(lc, title, tag):
    for _ in range(3):                                           # a long press gets lost now and then
        _, n = there(title)
        if not n:
            return 'no row'
        d.long_press(n)
        t0 = d.device_ms()
        if d.tap_label('Check Now', attempts=2, exact=True) is not None:
            break
        if not any((x['text'] or '').strip() == title for x in d.ui_nodes()):
            d.shell('input keyevent KEYCODE_BACK')
    else:
        return 'no menu'
    end, said = time.time() + 50, []
    while time.time() < end:                                     # its answer, in the app's own words: "ok, 12 ms", or "failed", after a second try "failed again"
        time.sleep(1)
        said = [l.split(tag, 1)[1].strip() for _, l in lc.lines_since(t0, r'proxy lists: check %s ' % tag)]
        if any(x.startswith('ok') or x.startswith('failed again') or x == 'failed' for x in said):
            break
    return {'s': round((d.device_ms() - t0) / 1000), 'said': [x[:44] for x in said]}


STATE = r'(?:account0: .*connection state \d ->|switch to state) %s'      # the engine says the first, tgnet's own connection the second


def goes_through(lc, title, host, seconds=45):
    """The user chooses it: when does Telegram hear from its server through it, and is it connected 10 s later?"""
    _, n = there(title)
    if not n:
        return 'no row'
    since, t0 = d.netlab('/log?since=0')['next'] - 1, d.device_ms()
    d.tap_timed(n)
    end, at = time.time() + seconds, None
    while time.time() < end and at is None:
        time.sleep(.7)
        conns, _ = d.lab_since(since)
        ups = [t for t, l in lc.lines_since(t0, STATE % '3')]
        if ups and any(c.get('host') == host and c.get('down', 0) > 300 for c in conns):
            at = ups[0] - t0
        elif not lc.lines_since(t0, STATE % r'\d') and sum(c.get('down', 0) for c in conns if c.get('host') == host) > 1500:
            at = d.device_ms() - t0                              # tgnet's own connection may change over so quickly that no other state is told
    time.sleep(10)
    states = [re.search(r'(\d)(?: \(|$)', l.strip()).group(1) for t, l in lc.lines_since(t0, STATE % r'\d')]
    conns = [c for c in d.lab_since(since)[0] if c.get('host') == host]
    return {'after_s': at and round(at / 1000, 1), 'still': states[-1:] == ['3'] if states else sum(c.get('down', 0) for c in conns) > 1500, 'drops': max(0, states.count('3') - 1),
            'connections': len(conns), 'brought': sum(c.get('down', 0) for c in conns)}


def scenario_verdict(lc, engines):
    """What Check Now says of a proxy, against what Telegram itself does with it. Whoever gets through is no proxy without an answer."""
    quick = ['203.0.113.%d' % i for i in (31, 32, 33)]
    only = [x for x in os.environ.get('CASES', '').split(',') if x]
    for e in engines:
        for part in ('address', *NAMED):
            kinds = {k: ('203.0.113.%d' % (41 + i), v) for i, (k, v) in enumerate(KINDS.items())} if part == 'address' else {part: ('203.0.113.60', {})}
            if only and part not in only and not (part == 'address' and set(only) & set(kinds)):
                continue
            name = f'verdict-{part}-{e}'
            host = {k: ip if part == 'address' else f'{part}-{e}-{int(time.time())}.{ip}.nip.io' for k, (ip, _) in kinds.items()}
            rules = [{'id': k, 'hosts': [ip], 'action': 'direct', 'to': DOORS[GOOD[0]], 'delay_ms': 60, **v} for k, (ip, v) in kinds.items()]
            rules += [{'id': 'quick ones', 'hosts': quick, 'action': 'direct', 'to': DOORS[GOOD[0]], 'delay_ms': 60}, {'id': 'lie', 'hosts': [LIE], 'action': 'hang'}]
            rules += profile('x', {'delay_ms': 60})['rules']
            doh = lambda shut: [{'id': 'doh shut', 'hosts': shut, 'action': 'hang'}] * bool(shut) + [{'id': 'doh', 'hosts': DOH, 'action': 'direct'}]
            prof = lambda shut: {'name': name, 'default': {'action': 'refuse'}, 'rules': doh(shut) + rules, 'dns': [{'name': r'.*nip\.io', 'action': 'poison', 'ip': LIE}]}
            d.netlab('/profile', prof(NAMED.get(part, [])))
            d.netlab('/kill', {})
            listed = [GOOD] + [(h, 443, GOOD[2]) for h in quick + list(host.values())]
            fresh(e, GOOD, name, listed)
            t0 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            came = until(lambda: lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+'), 60)
            opened = open_proxies()
            t1, last = d.device_ms(), d.device_ms()
            while d.device_ms() - t1 < 150_000 and d.device_ms() - last < 14_000:      # the screen checks them all by itself; until that is over
                time.sleep(2)
                last = max([last] + [t for t, _ in lc.lines_since(t1, r'proxy lists: check ')])
            d.screenshot(name + '-tested')
            if part == 'lie-lost':
                d.netlab('/profile', prof([]))
            for k, (ip, v) in kinds.items():
                if only and k not in only and part not in only:
                    continue
                title, tag = f'{host[k]}:443', d.check_tag('mtproto|%s|443|||%s' % (host[k], GOOD[2]))
                nodes, n = there(title)
                r = {'row': n and d.row_status(nodes, n)}
                r['by_the_screen'] = [l.split(tag, 1)[1].strip()[:44] for t, l in lc.lines_since(t1, r'proxy lists: check %s ' % tag)]
                r['check_now'] = [check_now(lc, title, tag) for _ in range(2)]
                r['telegram'] = goes_through(lc, title, ip)
                d.screenshot(f'{name}-{k}-in-use')
                r['check_now_in_use'] = check_now(lc, title, tag)
                back = goes_through(lc, f'{GOOD[0]}:443', GOOD[0])
                nodes, n = row_of(title)
                r['row_afterwards'] = n and d.row_status(nodes, n)
                word = lambda x: isinstance(x, dict) and any(y.startswith('ok') for y in x['said'])
                through = isinstance(r['telegram'], dict) and bool(r['telegram']['after_s']) and r['telegram']['still']
                measured = isinstance(r['telegram'], dict) and all(isinstance(x, dict) for x in r['check_now'] + [r['check_now_in_use']])
                d.step('verdict', engine=e, kind=k, measured=measured, ok=measured and all(word(x) == through for x in r['check_now']) and (not through or word(r['check_now_in_use'])),
                       says=[word(x) for x in r['check_now']], telegram_gets_through=through, chats=bool(came), opened=opened, back=isinstance(back, dict) and back['after_s'], **r)
                d.save_results()


def scenario_leaves(lc, engines, seconds):
    bad = {'cut16k': {'delay_ms': 40, 'stop_down': {'bytes': 16000, 'how': 'silent'}}, 'drops': {'delay_ms': 40, 'die_after_s': [3, 8]}}
    for case, spec in bad.items():
        for e in engines:
            name = f'leaves-{case}-{e}'
            rules = profile(name, {'delay_ms': 250})['rules']
            rules[0] = {'id': 'proxy ' + GOOD[0], 'hosts': [GOOD[0]], 'action': 'direct', 'to': DOORS[GOOD[0]], **spec}
            d.netlab('/profile', {'name': name, 'default': {'action': 'refuse'}, 'rules': rules})
            d.netlab('/kill', {})
            fresh(e, GOOD, name)
            head = ["<?xml version='1.0' encoding='utf-8' standalone='yes' ?>", '<map>']
            d.push_prefs('mainconfig', ('\n'.join(head + [
                '<boolean name="android_mtproto_engine" value="%s" />' % ('true' if e == 'rust' else 'false'),
                '<string name="proxy_ip">%s</string>' % GOOD[0], '<int name="proxy_port" value="443" />', '<string name="proxy_secret">%s</string>' % GOOD[2],
                '<int name="proxy_type" value="1" />', '<boolean name="proxy_enabled" value="true" />',
                '<string name="proxy_list">%s</string>' % proxy_list([GOOD, TLS]), '</map>']) + '\n').encode())
            user = subprocess.run([sys.executable, '-I', os.path.join(HERE, 'api.py'), 'prefs'], capture_output=True).stdout.decode()
            d.push_prefs('userconfing', user.replace('</map>', '<boolean name="proxyRotationEnabled" value="true" />\n<int name="proxyRotationTimeout" value="0" />\n</map>').encode())
            t0 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            left = None
            end = time.time() + seconds
            chats = 0
            while time.time() < end and chats < 400:
                time.sleep(2)
                got = lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')
                chats = sum(int(l.rsplit(' ', 1)[1]) for _, l in got)
                sw = lc.lines_since(t0, r'auto-switch round ended: switching to')
                left = sw[0][0] - t0 if sw else None
            took = (lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+') or [(t0, '')])[-1][0] - t0
            d.screenshot(name)
            said = [l.split('proxy lists: ', 1)[1][:110] for _, l in lc.lines_since(t0, r'proxy lists: (auto-switch round|.*keeps dropping)')]
            pages = [l.split('chat pages: ', 1)[1][:80] for _, l in lc.lines_since(t0, r'chat pages: ')]
            d.step('leaves', case=case, engine=e, ok=chats >= 400, left_after_s=left and round(left / 1000, 1), chats=chats, last_page_s=round(took / 1000, 1), log=said[:10], pages=pages[:6])


def scenario_deadone(lc, engines, seconds):
    """A new list, nobody has ever been asked, and the proxy in use is dead. One in ten works, and the filter cuts every connection through those (private run p122): how long after the first
    answer is the dead one left, and do the chats come (REVIEW R276)?"""
    proxies = [('203.0.113.%d' % i, 443, GOOD[2]) for i in range(100, 160)]
    alive = [proxies[i] for i in (17, 26, 33, 41, 48, 57)]
    for e in engines:
        name = f'deadone-{e}'
        rules = [{'id': 'alive', 'hosts': [p[0] for p in alive], 'action': 'direct', 'to': DOORS[GOOD[0]], 'delay_ms': 150, 'count': {'packets': [32, 45]}},
                 {'id': 'dead', 'hosts': [p[0] for p in proxies if p not in alive], 'action': 'hang'}] + profile(name, {'delay_ms': 250})['rules']
        d.netlab('/profile', {'name': name, 'default': {'action': 'refuse'}, 'rules': rules})
        d.netlab('/kill', {})
        fresh(e, proxies[0], name, proxies)
        user = subprocess.run([sys.executable, '-I', os.path.join(HERE, 'api.py'), 'prefs'], capture_output=True).stdout.decode()
        d.push_prefs('userconfing', user.replace('</map>', '<boolean name="proxyRotationEnabled" value="true" />\n<int name="proxyRotationTimeout" value="0" />\n</map>').encode())
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        first = until(lambda: lc.lines_since(t0, r'proxy lists: check \w+ ok'), seconds)
        left = first and until(lambda: lc.lines_since(t0, r'auto-switch round ended: switching to'), seconds)
        chats = left and until(lambda: sum(int(l.rsplit(' ', 1)[1]) for _, l in lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')) >= 100, 120)
        d.screenshot(name)
        s = lambda x: round((x[0][0] - t0) / 1000, 1) if x else None
        said = ['%s %s' % (round((t - t0) / 1000, 1), l.split('proxy lists: ', 1)[1][:110]) for t, l in lc.lines_since(t0, r'proxy lists: (auto-switch|connection to the proxy|the connection through)')]
        d.step('deadone', engine=e, ok=bool(left) and s(left) - s(first) <= 8 and bool(chats), first_answer_s=s(first), left_s=s(left), after_that_s=left and round(s(left) - s(first), 1), chats=bool(chats),
               checks=len(lc.lines_since(t0, r'proxy lists: check \w+ started')), log=said[:16])
        d.save_results()


def reset_dialogs(name):
    """Starts the app again and has it throw the list of chats away: Settings, two taps on the version, "Reset Dialogs". When that was tapped, or None."""
    w, h = d.SCREEN
    for _ in range(3):
        d.shell(f'am force-stop {d.PKG}')
        time.sleep(1)
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        time.sleep(6)
        open_settings()
        version = None
        for _ in range(9):
            version = next((n for n in d.ui_nodes() if re.search(r'v\d+\.\d+\.\d+ \(\d+\)', n['text'] or '')), None)
            if version and d.center(version)[1] < h * 0.84:     # not behind the tabs at the bottom (run 52385589932)
                break
            d.swipe_up()
            time.sleep(1)
        for _ in range(2):
            if version and version['b'][1] < h * 0.94 < version['b'][3]:   # at the end of the list it lies behind the tabs: there is a gap below them (run 52408814531)
                d.shell(f'input tap {d.center(version)[0]} {int(h * 0.94)}')
                time.sleep(1.2)
            elif version:
                d.tap_timed(version)
                time.sleep(1.2)
        tapped = d.tap_label('Reset Dialogs', attempts=3, name=name)
        if tapped:
            return tapped
    return None


def scenario_reset(lc, engines, seconds):
    """After a long absence the server says differenceTooLong, and Telegram replaces the whole list by the first page. Its own debug page
    (Settings, two taps on the version) does the same. The first page is a small one through a proxy: do the others follow? It comes when
    the app has just started and knows nothing about the connection yet, so it is started again before (run 51791470074 was not, and saw 100)."""
    for e in engines:
        name = 'reset-' + e
        proxy, prof = CASES['proxy']
        d.netlab('/profile', prof)
        d.netlab('/kill', {})
        fresh(e, proxy, name)
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        end = time.time() + 90
        while time.time() < end and sum(int(l.rsplit(' ', 1)[1]) for _, l in lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')) < 400:
            time.sleep(2)
        time.sleep(3)
        r = {'before': stored()}
        tapped = reset_dialogs(name)
        r['tapped'] = tapped is not None
        after = []
        end = time.time() + seconds
        while tapped and time.time() < end:
            after.append((round((d.device_ms() - tapped) / 1000, 1), stored().get('chats')))
            time.sleep(1.5)
        r['chats_after_s'] = after[:4] + after[-1:] if len(after) > 5 else after
        r['fewest'] = min((n for _, n in after if n is not None), default=None)
        r['pages'] = [int(l.rsplit(' ', 1)[1]) for _, l in lc.lines_since(tapped or 0, r'loaded folderId 0 loadType 0 count \d+')][:12] if tapped else None
        d.screenshot(name)
        d.step('reset', engine=e, ok=bool(after) and (after[-1][1] or 0) >= 100, **r)


def scenario_closed(lc, engines, seconds):
    """The user closes the app while the first chats arrive, and opens it again. Nobody touches the screen then. More than 100 of them are
    there: with fewer Telegram goes on by itself (runs 52194281674, 52196479665), as it loads a second page of the stored ones at its start,
    and where that is empty it asks the server."""
    def pages(since):
        return [(t, int(l.rsplit(' ', 1)[1])) for t, l in lc.lines_since(since, r'loaded folderId 0 loadType 0 count \d+')]
    for case in [x for x in os.environ.get('CASES', '').split(',') if x] or ['login', 'reset', 'direct']:
        for e in engines:
            name = f'closed-{case}-{e}'
            proxy, prof = CASES['direct' if case == 'direct' else 'edge']
            slow = {**profile(name, direct_spec={'delay_ms': 250}, shared=EDGE)} if case == 'direct' else prof
            d.netlab('/profile', CASES['proxy'][1] if case == 'reset' else slow)
            d.netlab('/kill', {})
            fresh(e, proxy, name)
            t0 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            r = {'case': case, 'engine': e}
            if case == 'reset':
                end = time.time() + 60
                while time.time() < end and sum(n for _, n in pages(t0)) < 400:
                    time.sleep(1)
                time.sleep(3)
                r['had'] = stored()
                d.netlab('/profile', slow)
                d.netlab('/kill', {})
                t0 = reset_dialogs(name)
                r['reset'] = t0 is not None
                if t0 is None:
                    d.step('closed', ok=False, **r)
                    continue
                end, fell = time.time() + 90, False                      # its first page has a line of its own in the log
                while time.time() < end:
                    n = stored().get('chats') or 0
                    fell = fell or n < 200
                    if fell and n >= 105:
                        break
            else:
                end = time.time() + 90
                while time.time() < end and sum(n for _, n in pages(t0)) < 100:
                    time.sleep(0.4)
                time.sleep(1)
            d.shell(f'am force-stop {d.PKG}')
            r['closed_with'] = stored()
            t1 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            end = time.time() + seconds
            while time.time() < end and sum(n for _, n in pages(t1)) + (r['closed_with'].get('chats') or 0) < 400:
                time.sleep(2)
            got = pages(t1)
            r['pages'] = [(round((t - t1) / 1000, 1), n) for t, n in got][:40]
            r['then'] = stored()
            d.screenshot(name)
            # The app goes on by itself until it has counted 400, and a chat that two pages have counts twice (R257: up to five of a hundred do).
            d.step('closed', ok=(r['then'].get('chats') or 0) >= 380, **r)


def until(found, seconds):
    end = time.time() + seconds
    while True:
        r = found()
        if r or time.time() > end:
            return r
        time.sleep(1)


def scenario_silence(lc, engines):
    """How long the engine waits for a connection that is silent grows with the ping that it has measured (private run p66: 44 and 47 s, during a login). tgnet
    waits for 16 s at most while requests wait, and so does the bridge (R256). LAG 0: as on a quick line."""
    for e in engines:
        for lag in (0, 10000, 20000) * int(os.environ.get('TIMES') or 1):
            name = f'silence-{e}-{lag}'
            spec = {'delay_ms': 80, **({'lag': {'from_s': 2, 'to_s': 90, 'ms': lag, 'rate': 0.6}} if lag else {})}
            d.netlab('/profile', profile(name, spec))
            d.netlab('/kill', {})
            fresh(e, GOOD, name)
            t0 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            up = until(lambda: lc.lines_since(t0, r'account0: .*connection state \d -> 3'), 60)
            time.sleep(max(0, (45 if lag > 10000 else 26) - (d.device_ms() - (up[0][0] if up else t0)) / 1000))
            before = [(t - t0, l[-90:]) for t, l in lc.lines_since(t0, r'account0: engine dc1 type 0x1 event 29|account0: engine connection is silent for')]
            frozen = d.netlab('/freeze', {}).get('frozen', 0)
            t1 = d.device_ms()
            # Something has to wait for an answer: names that the app does not know, one after the other
            for i in range(3):
                d.shell(f"am start -a android.intent.action.VIEW -d 'tg://resolve?domain=nobody{i}{t1 % 1000}' {d.PKG}", timeout=30)
                time.sleep(1)
            end = lambda: lc.lines_since(t1, r'account0: engine dc1 type 0x1 event 29|account0: engine connection is silent for|account0: .*connection state 3 -> \d|account0, dc\d+, type 1\) disconnected with reason')
            over = until(end, 100)
            asked = [t - t1 for t, l in lc.lines_since(t1, r'send request \S*resolveUsername')]
            pongs = [int(m.group(1)) for m in (re.search(r'DIAG pong after (\d+) ms', l) for _, l in lc.lines_since(t0, r'account0: DIAG pong after')) if m]
            waited = round((over[0][0] - t1) / 1000, 1) if over else None
            d.step('silence', engine=e, lag_ms=lag, ok=bool(frozen) and waited is not None and waited <= 19.5, waited_s=waited, by=over[0][1][-80:] if over else None, frozen=frozen,
                   asked_after_ms=asked[:3], longest_ping_ms=max(pongs, default=None), ends_before=before[:6])
            d.save_results()


def in_folders(truth):
    """The app's store against the server's folders: the pins and their order, how many of a folder's chats are there, and the gaps in the list (a folder's pins come by themselves, from far below)."""
    path, r = os.path.join(d.OUT, 'folders.db'), {}
    for part in ('', '-wal', '-shm'):
        with open(path + part, 'wb') as f:
            f.write(d.adb('exec-out', f'run-as {d.PKG} cat files/cache4.db{part}', timeout=60).stdout)
    try:
        c = sqlite3.connect(path)
        there = {x[0] - 6000000000 for x in c.execute('select did from dialogs')}
        pins = {i: [p - 6000000000 for _, p in sorted((n, p) for j, p, n in c.execute('select id, peer, pin from dialog_filter_pin_v2 where pin >= 0') if j == i)] for i in (2, 3)}   # pin < 0: a member, not pinned
        main = [x[0] - 6000000000 for x in c.execute('select did from dialogs where pinned > 0 order by pinned desc') if 0 <= x[0] - 6000000000 < 100000]
        r = {'chats': len(there), 'tabs': c.execute('select count(*) from dialog_filter where id > 1').fetchone()[0],
             'main_pins': 'all, in order' if main == PINNED else str(main)}
        c.close()
        apart = set(PINNED) | {i for f in truth for i in f['pins']}
        plain = {i for i in there if 0 <= i < 100000 and i not in apart}
        r['gaps'] = len([i for i in range(max(plain) + 1) if i not in there and i not in apart]) if plain else 0
        for f in truth:
            r[f['title']] = {'members': '%d of %d' % (len(there & set(f['members'])), len(f['members'])), 'pins': 'all, in order' if pins[f['id']] == f['pins'] else '%d of %d' % (len(set(pins[f['id']]) & set(f['pins'])), len(f['pins'])),
                             'pinned chats there': '%d of %d' % (len(there & set(f['pins'])), len(f['pins']))}
    except sqlite3.Error as e:
        r['error'] = str(e)
    finally:
        for part in ('', '-wal', '-shm'):
            if os.path.exists(path + part):
                os.remove(path + part)
    return r


def scenario_folders(lc, engines, nets, seconds):
    """A login into an account with folders, as a real one with 4,435 chats has them (round 23): private chats are rare among the first 400, and pinned from far below; some chats show a message that is much older
    than their place. When are the tabs there, with their pins in order? Then the user opens the tab of the people and scrolls: do its chats come, and does the list have no gap? (MOCK_FOLDERS=1)"""
    truth = api('/folders')
    for net in nets:
        for e in engines:
            name = f'folders-{net}-{e}'
            proxy, prof = CASES[net]
            d.netlab('/profile', prof)
            d.netlab('/kill', {})
            fresh(e, proxy, name)
            t0, n0 = d.device_ms(), api('/health')['calls']
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            tab = lambda: next((n for n in d.ui_nodes() if (n['desc'] or '').split('\n')[0].strip() == 'People'), None)
            there = until(tab, 180)
            r = {'net': net, 'engine': e, 'tabs_after_s': round((d.device_ms() - t0) / 1000) if there else None, 'at_first': in_folders(truth)}
            # how many chats are there after 20, 40 ... s of the login, untouched
            r['login'] = []
            while net == 'filter' and (d.device_ms() - t0) / 1000 < 100:
                r['login'].append([round((d.device_ms() - t0) / 1000), in_folders(truth).get('chats')])
                time.sleep(12)
            d.screenshot(name + '-tabs')
            course = []
            if there:
                d.tap_timed(there)
                time.sleep(3)
                d.screenshot(name + '-people')
                t1 = d.device_ms()
                while (d.device_ms() - t1) / 1000 < seconds:
                    r['scrolled'] = d.scroll_safely(5)[-90:]
                    time.sleep(3)
                    x = in_folders(truth)
                    course.append([round((d.device_ms() - t1) / 1000), x.get('chats'), x.get('gaps'), x.get('People', {}).get('members')])
                    if x.get('chats', 0) >= api('/health')['chats']:
                        break
                d.screenshot(name + '-end')
            r['at_the_end'] = x = in_folders(truth)
            calls = api('/calls?since=%d' % n0)
            asked = [(c.get('limit'), c.get('rows')) for c in calls if c['call'] == 'TL_messages_getDialogs' and c.get('folder') != 1]
            # A drag on a slow emulator may begin with a long press, and then it moves a pinned chat (run 52525631589): the tool's doing, and never on a real account.
            r['the_tool_moved_a_pin'] = any('updateDialogFilter' in c['call'] for c in calls)
            d.step('folders', ok=bool(there) and x.get('gaps') == 0 and (x.get('main_pins') == 'all, in order' or r['the_tool_moved_a_pin']) and (x.get('People', {}).get('pins') == 'all, in order' or r['the_tool_moved_a_pin']) and x.get('Bots', {}).get('pins') == 'all, in order' and x.get('chats', 0) >= (900 if net in ('proxy', 'direct', 'far') else 450),
                   course=course[:40], pages=len(asked), asked=asked[:60], **r)
            d.save_results()


def scenario_gap(lc, engines, seconds):
    """The first load was interrupted; the app starts again after a long absence, and a page of the old list is still on its way when the
    server has it throw that list away (getDifference: differenceTooLong). That page is ready last: a real server may take its time as well."""
    for e in engines:
        name = 'gap-' + e
        proxy, prof = CASES['edge']
        d.netlab('/profile', prof)
        d.netlab('/kill', {})
        fresh(e, proxy, name)
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        end = time.time() + 90
        while time.time() < end and sum(int(l.rsplit(' ', 1)[1]) for _, l in lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')) < 40:
            time.sleep(0.5)
        d.shell(f'am force-stop {d.PKG}')
        r = {'engine': e, 'closed_with': stored()}
        d.netlab('/profile', CASES['proxy'][1])
        d.netlab('/kill', {})
        n0 = api('/health')['calls']
        api('/once?call=TL_updates_getDifference&too_long=1&later=9000')
        api('/once?call=TL_messages_getDialogs&paged=1&later=25000')
        t1 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        time.sleep(1.5)
        for _ in range(14):                                         # to the end of what is there: the next page is asked for
            if any(c['call'] == 'TL_messages_getDialogs' and c.get('later') for c in api('/calls?since=%d' % n0)):
                break
            d.shell('input swipe %d %d %d %d 90' % (d.SCREEN[0] // 2, int(d.SCREEN[1] * 0.8), d.SCREEN[0] // 2, int(d.SCREEN[1] * 0.2)))
            time.sleep(0.5)
        time.sleep(seconds)
        t = {}
        for c in api('/calls?since=%d' % n0):
            if c['call'] in ('TL_updates_getDifference', 'TL_messages_getDialogs', 'TL_messages_getPinnedDialogs') and c.get('folder') != 1:
                t.setdefault('asked', []).append([round((c['t'] - t1) / 1000, 1), c['call'].split('_get')[1], c.get('offset_id'), c.get('rows'), ('TOO_LONG ' if c.get('too_long') else '') + ('ready after %d ms' % c['later'] if c.get('later') else '')])
        r.update(t)
        r['then'] = stored()
        d.screenshot(name)
        d.step('gap', ok='holes' not in r['then'] and (r['then'].get('chats') or 0) >= 400, **r)


def scenario_stuck(lc, engines, seconds):
    """All chats are there, and the app starts again after a long absence, where every connection carries only so many bytes. The list is new
    when two answers have come, the pinned chats and the first page: do they get through together, and what follows?"""
    for net, e in [(n, e) for n in ([x for x in os.environ.get('CASES', '').split(',') if x] or ['cut16k']) for e in engines]:
        name = f'stuck-{net}-{e}'
        proxy, prof = CASES['proxy']
        d.netlab('/profile', prof)
        d.netlab('/kill', {})
        fresh(e, proxy, name)
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        end = time.time() + 90
        while time.time() < end and sum(int(l.rsplit(' ', 1)[1]) for _, l in lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')) < 400:
            time.sleep(1)
        time.sleep(3)
        d.shell(f'am force-stop {d.PKG}')
        r = {'net': net, 'engine': e, 'had': stored()}
        d.netlab('/profile', CASES[net][1])
        d.netlab('/kill', {})
        n0 = api('/health')['calls']
        since = d.netlab('/log?since=0')['next'] - 1
        api('/once?call=TL_updates_getDifference&too_long=1')
        t1 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        course, end = [], time.time() + seconds
        while time.time() < end and not (course and min(n or 999 for _, n in course) < 200 and (course[-1][1] or 0) >= 400):
            time.sleep(5)
            n = stored().get('chats')
            if not course or course[-1][1] != n:
                course.append([round((d.device_ms() - t1) / 1000), n])
        r['chats_after_s'] = course[:30]
        r['asked'] = [[round((c['t'] - t1) / 1000, 1), c['call'].split('_get')[1], c.get('offset_id'), c.get('limit'), c.get('bytes'), 'TOO_LONG' if c.get('too_long') else '']
                      for c in api('/calls?since=%d' % n0) if c['call'] in ('TL_updates_getDifference', 'TL_messages_getDialogs', 'TL_messages_getPinnedDialogs') and c.get('folder') != 1][:40]
        r['said'] = [[round((t - t1) / 1000, 1), l.split('chat pages: ', 1)[1][:70]] for t, l in lc.lines_since(t1, r'chat pages: ')][:10]
        conns, _ = d.lab_since(since)
        via = [c for c in conns if c.get('host') in DOORS]
        r['connections'] = len(via)
        r['titles'] = title()[0]
        d.screenshot(name)
        began = [n for _, n in course if n is not None and n < 200]
        d.step('stuck', ok=bool(began) and course[-1][1] > began[0], **r)


def add_by_link(link, shot):
    """Opens the link of a list and presses the sheet's button; False if there was no sheet."""
    d.view(link)
    for _ in range(20):
        time.sleep(1.5)
        nodes = d.ui_nodes()
        if any('proxies' in x and 'from' in x for x in d.ui_texts(nodes)):
            b = d.sheet_button(nodes)
            d.screenshot(shot)
            if b is not None:
                d.tap_timed(b)
                return True
    return False


def what_is_kept(tag):
    """Everything of the user's that an update must not touch: the proxies and lists, the proxy in use, the settings, the chats."""
    xml = d.read_prefs()[1]
    state = d.dump_state(xml, tag)
    lists = [{'title': x.get('title'), 'source': x.get('sourceType'), 'proxies': sorted(str(m['id']) for m in x.get('members', []))}
             for x in state.get('lists', [])]
    main = {k: (re.search(r'name="%s"(?: value="([^"]*)"\s*/>|>([^<]*)<)' % k, xml) or [None] * 3) for k in ('proxy_ip', 'proxy_port', 'proxy_enabled', 'android_mtproto_engine')}
    return {'lists': lists, 'settings': {k: (m[1] or m[2]) if m[0] else None for k, m in main.items()}}


def scenario_update(lc, engines, seconds):
    """This version over the one the user has. There the list of chats had come only in part, or not at all, and connections carry 16 KB; or
    (reset, on an ordinary network) that version had thrown all but the first page away after a long absence, and never fetched the others, or
    (short, REVIEW R257) it had taken its list for complete at the first chat that shows an old message, and stored that.
    Do the account, the lists, the proxy in use and the chats stay, and do the other chats come now? Telegram goes on by itself with a list
    whose end is on the screen, or whose last page came in this start (DialogsActivity.checkListLoad); a longer one has to be scrolled."""
    import glob
    old = sorted(glob.glob(os.path.join(os.environ.get('BASELINE_APK_DIR', 'apk-baseline'), '**', '*.apk'), recursive=True))
    if not old:
        d.step('update', ok=False, error='no older APK (BASELINE_RUN_ID)')
        return
    new = d.APK_PATH[0]
    url = 'https://raw.githubusercontent.com/%s/%s/.github/emulator/mock/list.txt' % (os.environ['GITHUB_REPOSITORY'], os.environ['GITHUB_SHA'])
    link = 'tg://proxy?list=' + urllib.parse.quote(url, safe='') + '&name=Lab'
    out = {'action': 'direct'}                                   # the list is on GitHub
    for case in [x for x in os.environ.get('CASES', '').split(',') if x] or ['none', 'part', 'reset']:
        for e in engines:
            name = f'update-{case}-{e}'
            r = {'case': case, 'engine': e}
            d.adb('uninstall', d.PKG, timeout=120)
            i = d.adb('install', '-r', '-g', old[0], timeout=300)
            r['old_installed'] = 'Success' in (i.stdout + i.stderr).decode('utf-8', 'replace')
            cut = {**CASES['proxy' if case in ('reset', 'short') else 'cut16k'][1], 'default': out}
            d.netlab('/profile', {**CASES['edge'][1], 'default': out} if case == 'part' else cut)
            d.netlab('/kill', {})
            fresh(e, GOOD, name)
            t0 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            end = time.time() + 60
            while time.time() < end:
                got = [int(l.rsplit(' ', 1)[1]) for _, l in lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+')]
                if case == 'part' and sum(got) > 0 or case == 'reset' and sum(got) >= 400:
                    break
                time.sleep(0.7)
            if case == 'short':
                for _ in range(60):
                    d.shell('input swipe %d %d %d %d 120' % (d.SCREEN[0] // 2, int(d.SCREEN[1] * 0.8), d.SCREEN[0] // 2, int(d.SCREEN[1] * 0.2)))
                    time.sleep(0.6)
                r['had_all'] = stored()
            if case == 'reset':
                time.sleep(3)
                r['had_all'] = stored()
                r['reset'] = reset_dialogs(name) is not None
                time.sleep(15)
            d.netlab('/profile', cut)
            d.netlab('/kill', {})
            r['list_added'] = add_by_link(link, name + '-1-sheet')
            time.sleep(25)
            d.screenshot(name + '-2-old')
            r['before'] = {**what_is_kept(name + '-before'), 'chats': stored()}
            i = d.adb('install', '-r', '-g', new, timeout=300)      # over the running app, as a user does
            said = (i.stdout + i.stderr).decode('utf-8', 'replace')
            r['updated'] = 'Success' in said or said[-200:]
            t1 = d.device_ms()
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            time.sleep(6)
            d.screenshot(name + '-3-new')
            r['first_screen'] = title()[1]
            r['right_after'] = {**what_is_kept(name + '-after'), 'chats': stored()}
            pages = []

            def look():
                pages[:] = [(round((t - t1) / 1000, 1), int(l.rsplit(' ', 1)[1])) for t, l in lc.lines_since(t1, r'loaded folderId 0 loadType 0 count \d+')]
                return sum(n for _, n in pages)
            end = time.time() + 60
            while time.time() < end:
                time.sleep(3)
                look()
            r['came_untouched'] = look()
            had = (r['before']['chats'].get('chats') or 0)
            swipes, came, since = 0, look(), 0.0
            end = time.time() + seconds
            while time.time() < end and had + look() < 400:
                if look() != came:
                    came, since = look(), time.time()
                if time.time() - since > 6 and swipes < 150:        # to the end of what is there, and again if nothing follows by itself
                    d.shell('input swipe %d %d %d %d 120' % (d.SCREEN[0] // 2, int(d.SCREEN[1] * 0.8), d.SCREEN[0] // 2, int(d.SCREEN[1] * 0.2)))
                    swipes += 1
                    time.sleep(1.2)
                else:
                    time.sleep(2)
            r['swipes'] = swipes
            r['pages'] = pages[:30]
            r['chats_at_the_end'] = stored()
            d.screenshot(name + '-4-end')
            r['kept'] = all(r['before'][k] == r['right_after'][k] for k in ('lists', 'settings')) and bool(r['before']['lists'])
            for k in ('before', 'right_after'):                     # the lists themselves are in the state files
                r[k]['lists'] = [(x['title'], x['source'], len(x['proxies'])) for x in r[k]['lists']]
            r['alive'] = d.adb('shell', f'pidof {d.PKG}').stdout.strip() != b''
            d.step('update', ok=r['updated'] is True and r['kept'] and (r['right_after']['chats'].get('chats') or 0) >= had
                   and (r['chats_at_the_end'].get('chats') or 0) >= 400 and r['alive'], **r)


def scenario_firstlist(lc, engines):
    """A new user where Telegram is blocked: the app, just installed, the link of a list, the sheet's button, "Connect to the fastest"."""
    url = 'https://raw.githubusercontent.com/%s/%s/.github/emulator/mock/list.txt' % (os.environ['GITHUB_REPOSITORY'], os.environ['GITHUB_SHA'])
    link = 'tg://proxy?list=' + urllib.parse.quote(url, safe='') + '&name=Lab'
    dead = ['203.0.113.%d' % (100 + i) for i in range(1, 11)]
    good = [r for r in profile('x', {'delay_ms': 60})['rules'] if r['id'] != 'telegram']
    rules = [{'id': 'dead', 'hosts': dead, 'action': 'hang'}, {'id': 'telegram', 'cidr': ['telegram'], 'action': 'hang'}] + good
    for e in engines:
        name = 'firstlist-' + e
        d.netlab('/profile', {'name': name, 'default': {'action': 'direct'}, 'rules': rules, 'dns': []})
        d.netlab('/kill', {})
        d.shell(f'am force-stop {d.PKG}')
        time.sleep(1)
        d.shell(f"run-as {d.PKG} sh -c 'rm -rf files databases shared_prefs cache no_backup; mkdir -p files shared_prefs'")
        d.push_prefs('mainconfig', ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n<boolean name=\"android_mtproto_engine\" value=\"%s\" />\n</map>\n"
                                    % ('true' if e == 'rust' else 'false')).encode())
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        time.sleep(4)
        d.screenshot(name + '-0-new')
        t0 = d.device_ms()
        d.view(link)
        r = {'sheet': False}
        for _ in range(20):
            time.sleep(1.5)
            nodes = d.ui_nodes()
            if any('proxies' in x and 'from' in x for x in d.ui_texts(nodes)):
                b = d.sheet_button(nodes)
                d.screenshot(name + '-1-sheet')
                r['sheet'] = b is not None
                if b is not None:
                    d.tap_timed(b)
                break
        added = d.device_ms()
        end = time.time() + 45
        while time.time() < end:                                 # the row says the best one's time as soon as one has answered
            time.sleep(0.7)
            if any(re.search(r'Connect to the fastest\s+\d+ ms', x) for x in d.ui_texts(d.ui_nodes())):
                r['fastest_there_s'] = round((d.device_ms() - added) / 1000, 1)
                break
        d.screenshot(name + '-2-checked')
        ok = lc.lines_since(added, r'proxy lists: check \S+ ok, \d+ ms')
        r['first_answer_s'] = ok and round((ok[0][0] - added) / 1000, 1) or None
        r['answered'] = len({re.search(r'check (\S+) ok', l).group(1) for _, l in ok})
        r['screen'] = [x for x in d.ui_texts(d.ui_nodes()) if re.search(r'proxies|online|fastest|Unavailable|Available|Checking', x)][:14]
        tapped = d.tap_label('Connect to the fastest', attempts=2)
        if tapped:
            end = time.time() + 45
            while time.time() < end and not lc.lines_since(tapped, UP):
                time.sleep(1)
            got = lc.lines_since(tapped, UP)
            r['connected_after_tap_s'] = round((got[0][0] - tapped) / 1000, 1) if got else None
        time.sleep(4)
        d.screenshot(name + '-3-end')
        r['end'] = [x for x in d.ui_texts(d.ui_nodes()) if re.search(r'onnect|online|Unavailable|Available', x)][:10]
        d.step('firstlist', engine=e, ok=r.get('connected_after_tap_s') is not None, **r)


def scenario_recovers(lc, engines):
    """The proxy in use says nothing for a while, as when a filter or a congested line lets nothing through, and then works again. The phone notices no change of its network. Auto-switch
    is off. How long after that is Telegram connected again? In the middle of its work, and `new`: the first time, right after a login, when it has no temporary key yet (private
    run p109, REVIEW R265: the pauses between the key exchanges grew to 48 s, three minutes in all)."""
    good, silent = CASES['proxy'][1], CASES['silent'][1]
    times = [int(x) for x in os.environ.get('CASES', '').split(',') if x.isdigit()] or [45, 120]
    for e, new, quiet in [(e, n, q) for e in engines for n in (True, False) for q in times]:
        with contextlib.nullcontext():
            name = f'recovers-{"new-" if new else ""}{quiet}-{e}'
            d.netlab('/profile', silent if new else good)
            d.netlab('/kill', {})
            fresh(e, GOOD, name)
            t0 = d.device_ms()
            since = d.netlab('/log?since=0')['next'] - 1
            d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
            if not new:
                until(lambda: lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+'), 60)
                time.sleep(8)
                since = d.netlab('/log?since=0')['next'] - 1
            d.netlab('/profile', silent)
            d.netlab('/kill', {})
            t1 = d.device_ms()
            time.sleep(quiet)
            d.netlab('/profile', good)
            t2 = d.device_ms()
            up = lambda: [t for t, l in lc.lines_since(t2, UP)]
            until(up, 120)
            got = up()
            tries = sorted(round((c['t0'] - t1) / 1000 + (0), 1) for c in d.lab_since(since)[0] if c.get('host') == GOOD[0])
            # the lab's clock and the device's are not the same: only the distances between the attempts say something
            gaps = [round(b - a, 1) for a, b in zip(tries, tries[1:])]
            d.step('recovers', engine=e, new=new, quiet_s=quiet, ok=bool(got) and got[0] - t2 <= (15_000 if new else 21_000),   # the engine's longest pause in the middle of its work: 17 to 20 s (six runs)
                    back_after_s=round((got[0] - t2) / 1000, 1) if got else None, attempts=len(tries), longest_pause_s=max(gaps or [0]), pauses=gaps[-12:])
            d.save_results()


def scenario_crawl(lc):
    """A weak line that is full (REVIEW R272, emulator run 52513893785): the connection ends, and from then on an answer takes 24 s. Is there a connection again, and when? `known`: the
    pings had been slow before that; else nobody knows. Only the engine: tgnet's own connection gives an attempt 16 s at most, in Telegram without our changes as well."""
    good, weak, full = CASES['proxy'][1], profile('weak', {'delay_ms': 1500}), profile('full', {'delay_ms': 12_000})
    for known in (True, False):
        name = 'crawl-' + ('known' if known else 'unknown')
        d.netlab('/profile', weak if known else good)
        d.netlab('/kill', {})
        fresh('rust', GOOD, name)
        t0 = d.device_ms()
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        until(lambda: lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+'), 90)
        time.sleep(25)
        since = d.netlab('/log?since=0')['next'] - 1
        d.netlab('/profile', full)
        d.netlab('/kill', {})
        t1 = d.device_ms()
        time.sleep(3)
        up = lambda: [t for t, l in lc.lines_since(t1 + 3_000, UP)]
        until(up, 240)
        got = up()
        tries = sorted(c['t0'] for c in d.lab_since(since)[0] if c.get('host') == GOOD[0])
        # Where nobody knows that the line is slow the engine's own limits, some 17 s, end every attempt, in Telegram without our changes as well: that is only told.
        d.step('crawl', known=known, ok=(bool(got) and got[0] - t1 <= 150_000) if known else None, back_after_s=round((got[0] - t1) / 1000, 1) if got else None, attempts=len(tries),
               pauses=[round((b - a) / 1000, 1) for a, b in zip(tries, tries[1:])][:16],
               ends=[re.sub(r'.*code \d+ ', '', l)[:20] for _, l in lc.lines_since(t1, r'account0: engine dc\d type 0x1 event 29')][:16])
        d.save_results()


def scenario_autotest(lc, engines):
    """Which proxies are tested by themselves (REVIEW R258). Three lists come while it is off: nobody is asked, and the rows say so. "Connect to the fastest" tests the list
    that is open, and that one alone. "Open list": the next tab is tested when it is opened, the third is not. "All lists": now that one is, too. After a restart the choice is there."""
    base = 'https://raw.githubusercontent.com/%s/%s/.github/emulator/mock/' % (os.environ['GITHUB_REPOSITORY'], os.environ['GITHUB_SHA'])
    alive = ['203.0.113.%d' % i for i in range(121, 139)]
    dead = ['203.0.113.%d' % (100 + i) for i in range(1, 11)]
    rules = [{'id': 'dead', 'hosts': dead, 'action': 'hang'}, {'id': 'alive', 'hosts': alive, 'action': 'direct', 'to': DOORS[GOOD[0]], 'delay_ms': 60}] + profile('x', {'delay_ms': 60})['rules']
    for e in engines:
        name = 'autotest-' + e
        d.netlab('/profile', {'name': name, 'default': {'action': 'direct'}, 'rules': rules, 'dns': []})
        d.netlab('/kill', {})
        fresh(e, GOOD, name)
        _, xml = d.read_prefs()
        d.push_prefs('mainconfig', xml.replace('</map>', '<int name="proxy_auto_test" value="2" />\n</map>').encode())
        t0, r = d.device_ms(), {}
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        until(lambda: lc.lines_since(t0, r'loaded folderId 0 loadType 0 count \d+'), 60)
        for f, n in (('list.txt', 'One'), ('list2.txt', 'Two'), ('list3.txt', 'Three')):
            r['added_' + n] = add_by_link('tg://proxy?list=' + urllib.parse.quote(base + f, safe='') + '&name=' + n, f'{name}-sheet-{n}')
            time.sleep(6)
        r['screen'] = open_proxies()
        d.tap_tab_scrolling('Three')
        time.sleep(15)
        state = d.dump_state(d.read_prefs()[1], name)
        tags = {}
        for l in state.get('lists', []):
            if l.get('sourceType') == 'url':
                tags[l['title']] = {d.check_tag(m) for m in d.list_members(state, l['id'])[0]} - {d.check_tag('mtproto|%s|%s|||%s' % GOOD)}
        asked = lambda since: {k: len(v & d.started_tags(lc, since)) for k, v in tags.items()}
        texts = lambda: d.ui_texts(d.ui_nodes())
        r['lists'] = {k: len(v) for k, v in tags.items()}
        r['off_asked'] = asked(t0)
        x = texts()
        r['off_screen'] = [v for v in x if re.search(r'Auto-test|^Off$|Not tested|^\d+ proxies|fastest|Unavailable|Checking', v)][:9]
        d.screenshot(name + '-1-off')
        t2 = d.device_ms()
        d.page_to_top()
        r['tapped_fastest'] = d.tap_label('Connect to the fastest', attempts=3) is not None
        until(lambda: asked(t2).get('Three', 0) >= len(tags.get('Three', [1])), 40)
        time.sleep(4)
        r['fastest_asked'] = asked(t2)
        d.screenshot(name + '-2-tested')

        def choose(what, shot):
            d.page_to_top()
            t = d.device_ms()
            ok = d.tap_label('Auto-test proxies', attempts=3) is not None
            time.sleep(1.5)
            d.screenshot(shot)
            r['menu'] = [v for v in texts() if v in ('Open list', 'All lists', 'Off') or 'shows your IP' in v or 'while this screen' in v]
            return t if ok and d.tap_label(what, attempts=3, exact=True) is not None else None
        t3 = choose('Open list', name + '-3-menu')
        time.sleep(6)
        d.tap_tab_scrolling('Two')
        until(lambda: asked(t3 or t2).get('Two', 0) >= len(tags.get('Two', [1])), 40)
        time.sleep(8)
        r['open_list_asked'] = asked(t3 or t2)
        d.screenshot(name + '-4-open-list')
        t4 = choose('All lists', name + '-5-menu')
        until(lambda: asked(t4 or t3 or t2).get('One', 0) >= len(tags.get('One', [1])), 60)
        time.sleep(3)
        r['all_lists_asked'] = asked(t4 or t3 or t2)
        d.shell(f'am force-stop {d.PKG}')
        time.sleep(1)
        d.shell(f'am start -W -n {d.PKG}/{d.ACTIVITY}', timeout=90)
        time.sleep(6)
        r['screen_again'] = open_proxies()
        x = texts()
        r['after_restart'] = [v for v in x if re.search(r'Auto-test|All lists|Open list|^Off$', v)][:4]
        d.screenshot(name + '-6-restarted')
        n = r['lists']
        ok = (len(n) == 3 and not any(r['off_asked'].values()) and any('Not tested' in v for v in r['off_screen']) and r['fastest_asked'] == {'One': 0, 'Two': 0, 'Three': n.get('Three')}
              and t3 is not None and r['open_list_asked'].get('Two') == n.get('Two') and r['open_list_asked'].get('One') == 0 and t4 is not None and r['all_lists_asked'].get('One') == n.get('One')
              and any('All lists' in v for v in r['after_restart']))
        d.step('autotest', engine=e, ok=ok, **r)


def main():
    lc = None
    code = 0
    try:
        d.device_ms()
        d.shell('svc wifi disable')
        time.sleep(4)
        import glob
        apk = sorted(glob.glob(os.path.join(d.APK_DIR, '**', '*.apk'), recursive=True))[0]
        r = d.adb('install', '-r', '-g', apk, timeout=300)
        out = (r.stdout + r.stderr).decode('utf-8', 'replace').strip()
        d.step('install', output=out[-200:], health=api('/health'))
        if 'Success' not in out:
            raise RuntimeError('install failed: ' + out[-300:])
        d.APK_PATH[0] = apk
        lc = d.Logcat()
        cases = [x for x in os.environ.get('CASES', '').split(',') if x] or list(CASES)
        engines = [x for x in os.environ.get('ENGINES', 'rust,classic').split(',') if x]
        if 'chats' in d.SCENARIOS:
            for net in cases:
                for e in engines:
                    for _ in range(int(os.environ.get('TIMES', '1'))):
                        chats_case(lc, net, e, int(os.environ.get('SECONDS_EACH', '150')))
        if 'state' in d.SCENARIOS:
            scenario_state(lc, engines)
        if 'names' in d.SCENARIOS:
            scenario_names(lc, engines, int(os.environ.get('SECONDS_EACH', '90')))
        if 'dnsmenu' in d.SCENARIOS:
            scenario_dnsmenu(lc, engines)
        if 'recovers' in d.SCENARIOS:
            scenario_recovers(lc, engines)
        if 'crawl' in d.SCENARIOS:
            scenario_crawl(lc)
        if 'autotest' in d.SCENARIOS:
            scenario_autotest(lc, engines)
        if 'verdict' in d.SCENARIOS:
            scenario_verdict(lc, engines)
        if 'leaves' in d.SCENARIOS:
            scenario_leaves(lc, engines, int(os.environ.get('SECONDS_EACH', '240')))
        if 'deadone' in d.SCENARIOS:
            scenario_deadone(lc, engines, int(os.environ.get('SECONDS_EACH') or 200))
        if 'reset' in d.SCENARIOS:
            scenario_reset(lc, engines, int(os.environ.get('SECONDS_EACH') or 60))
        if 'closed' in d.SCENARIOS:
            scenario_closed(lc, engines, int(os.environ.get('SECONDS_EACH') or 200))
        if 'gap' in d.SCENARIOS:
            scenario_gap(lc, engines, int(os.environ.get('SECONDS_EACH') or 60))
        if 'folders' in d.SCENARIOS:
            scenario_folders(lc, engines, cases, int(os.environ.get('SECONDS_EACH') or 180))
        if 'silence' in d.SCENARIOS:
            scenario_silence(lc, engines)
        if 'stuck' in d.SCENARIOS:
            scenario_stuck(lc, engines, int(os.environ.get('SECONDS_EACH') or 240))
        if 'update' in d.SCENARIOS:
            scenario_update(lc, engines, int(os.environ.get('SECONDS_EACH') or 420))
        if 'firstlist' in d.SCENARIOS:
            scenario_firstlist(lc, engines)
        if 'newinstall' in d.SCENARIOS:
            scenario_newinstall(lc, engines, int(os.environ.get('SECONDS_EACH', '150')))
        if 'miniapp' in d.SCENARIOS:
            scenario_miniapp(lc, engines)
    except Exception as e:  # noqa: BLE001
        code = 1
        d.RESULTS['error'] = repr(e)
        d.log('ERROR', traceback.format_exc())
        d.screenshot('99-error')
    finally:
        try:
            d.collect_anr('end of run')
        except Exception as e:  # noqa: BLE001
            d.log('ANR collection failed:', repr(e))
        d.RESULTS['app_anr'] = d.APP_ANRS
        if lc:
            lc.close()
            import gzip
            with open(lc.path, 'rb') as a, gzip.open(lc.path + '.gz', 'wb') as b:
                b.write(a.read())
            with open(lc.path, 'rb') as a, open(lc.path[:-4] + '-app.txt', 'wb') as b:
                for raw in a:
                    if re.search(rb'tmessages|tgnet|engine|proxy|AndroidRuntime|FATAL', raw):
                        b.write(raw)
            os.remove(lc.path)
        d.RESULTS['finished'] = time.strftime('%Y-%m-%d %H:%M:%S UTC', time.gmtime())
        d.save_results()
    sys.exit(code)


if __name__ == '__main__':
    main()
