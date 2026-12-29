#!/usr/bin/env python3
"""Drives the Proxy Lists debug build of Telegram on an Android emulator and measures, on the device's own clock:
  sweep    - time from opening the proxy screen until every proxy of the list has a check result;
  failover - time from connecting to a broken proxy (no answer / wrong secret) until Auto-switch picks a working one;
  sticky   - whether a working proxy is kept: 5 min on screen, then 2 min in the background, then 1 min on screen.
Everything is read from the app itself: its saved state (shared_prefs via run-as, decoded by DumpState with the app's
own core code) and its debug log (logcat). Writes out/: results.json, summary.md, driver.log, logcat, screenshots,
screen recordings, state copies. Pre-login only: no Telegram account is used.

Environment: LIST_LINK (a list link, tg://proxy?list=...), SCENARIOS (comma list), APK_DIR, DUMP_CP (DumpState classpath)."""
import asyncio
import glob
import gzip
import threading
import json
import os
import re
import struct
import subprocess
import sys
import time
import traceback
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

PKG = 'org.telegram.messenger.beta'
ACTIVITY = 'org.telegram.ui.LaunchActivity'
OUT = os.path.abspath(os.environ.get('OUT_DIR', 'out'))
LIST_LINK = os.environ.get('LIST_LINK', '')


def list_url(link=None):
    """The list's address that a list link carries (SPEC §3: tg://proxy?list=<url>)."""
    return urllib.parse.parse_qs(urllib.parse.urlsplit(link or LIST_LINK).query)['list'][0]
SCENARIOS = [s.strip() for s in os.environ.get('SCENARIOS', 'sweep,failover,blip,sticky').split(',') if s.strip()]
APK_DIR = os.environ.get('APK_DIR', 'apk')
DUMP_CP = os.environ.get('DUMP_CP', 'build/dump')
BLACKHOLE = '192.0.2.1'  # TEST-NET-1 (RFC 5737): never answers
BLACKHOLE_SECRET = 'dd0123456789abcdef0123456789abcdef'

os.makedirs(OUT, exist_ok=True)
RESULTS = {'started': time.strftime('%Y-%m-%d %H:%M:%S UTC', time.gmtime()), 'scenarios': SCENARIOS, 'steps': []}
_logf = open(os.path.join(OUT, 'driver.log'), 'a', encoding='utf-8')


def log(*parts):
    line = time.strftime('%H:%M:%S ') + ' '.join(str(p) for p in parts)
    print(line, flush=True)
    _logf.write(line + '\n')
    _logf.flush()


def save_results():
    with open(os.path.join(OUT, 'results.json'), 'w', encoding='utf-8') as f:
        json.dump(RESULTS, f, indent=1, ensure_ascii=False)


APP_ANRS = []        # Telegram's own ANRs this run: where, the trace files, the main thread's stack
_anr_reported = [0]  # how many of them a step has reported already


def step(name, **data):
    data['step'] = name
    collect_anr('step ' + name)
    if len(APP_ANRS) > _anr_reported[0]:
        # The app stopped responding during this step: it fails, whatever its checks say (the run goes on, to show
        # whether the app recovers, but a freeze never hides behind a later pass).
        data['app_anr'] = APP_ANRS[_anr_reported[0]:]
        data['ok'] = False
        _anr_reported[0] = len(APP_ANRS)
    RESULTS['steps'].append(data)
    log('STEP', name, json.dumps(data, ensure_ascii=False)[:600])
    save_results()


# ---------------------------------------------------------------- adb

def adb(*args, timeout=60):
    try:
        return subprocess.run(['adb', *args], capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        log('adb timeout:', ' '.join(args)[:200])
        return subprocess.CompletedProcess(args, 124, b'', b'timeout')


def shell(cmd, timeout=60):
    r = adb('shell', cmd, timeout=timeout)
    return r.stdout.decode('utf-8', 'replace')


NANO_DATE = None


def device_ms():
    """Device wall clock in ms (the clock of the app's lastCheckAt)."""
    global NANO_DATE
    if NANO_DATE is None:
        out = shell('date +%s%N').strip()
        NANO_DATE = out.isdigit() and len(out) >= 18
        log('device date +%s%N:', out, '-> nanosecond clock' if NANO_DATE else '-> second clock')
    if NANO_DATE:
        out = shell('date +%s%N').strip()
        if not out.isdigit():  # run 48350942843: the emulator process died (its console port refused `emu kill`)
            raise RuntimeError('adb lost the emulator: `date` returned %r' % out[:80])
        return int(out) // 1_000_000
    return int(shell('date +%s').strip()) * 1000 + 500


def shell_timed(cmd, timeout=60):
    """Runs cmd on the device right after reading the device clock; returns (ms, output of cmd)."""
    fmt = '%s%N' if NANO_DATE else '%s'
    out = shell(f'date +{fmt}; {cmd}', timeout=timeout)
    first, _, rest = out.partition('\n')
    first = first.strip()
    if not first.isdigit():  # runs 48350942843, 48360636112: the emulator process had died
        raise RuntimeError('adb lost the emulator: `date` returned %r' % first[:80])
    ms = int(first) // 1_000_000 if NANO_DATE else int(first) * 1000 + 500
    return ms, rest


def screenshot(name):
    r = adb('exec-out', 'screencap', '-p', timeout=30)
    if r.returncode == 0 and r.stdout[:4] == b'\x89PNG':
        with open(os.path.join(OUT, name + '.png'), 'wb') as f:
            f.write(r.stdout)
    else:
        log('screenshot failed:', name)


def start_recording(name, seconds=180, size='540x1170', bitrate=1500000):
    return subprocess.Popen(['adb', 'shell', 'screenrecord', '--time-limit', str(seconds), '--bit-rate', str(bitrate),
                             '--size', size, f'/sdcard/{name}.mp4'],
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def stop_recording(proc, name):
    if proc is None:
        return
    if proc.poll() is None:
        shell('pkill -INT screenrecord')
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.kill()
    time.sleep(2)
    adb('pull', f'/sdcard/{name}.mp4', os.path.join(OUT, name + '.mp4'), timeout=120)
    shell(f'rm -f /sdcard/{name}.mp4')


# ---------------------------------------------------------------- UI

SCREEN = [1080, 2340]
APK_PATH = [None]
RTL = [False]  # the screen mirrored (scenario rtl): pages swipe the other way


def ui_nodes():
    for attempt in range(3):
        out = shell('rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml', timeout=60)
        i = out.find('<?xml')
        if i >= 0 and '</hierarchy>' in out:
            try:
                root = ET.fromstring(out[i:out.rindex('</hierarchy>') + len('</hierarchy>')])
            except ET.ParseError as e:
                log('ui dump parse error:', e)
                continue
            nodes = []
            for n in root.iter('node'):
                m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', n.get('bounds', ''))
                if not m:
                    continue
                nodes.append({'text': BIDI_MARKS.sub('', n.get('text', '')), 'desc': BIDI_MARKS.sub('', n.get('content-desc', '')), 'cls': n.get('class', ''),
                              'clickable': n.get('clickable') == 'true', 'checked': n.get('checked') == 'true',
                              'enabled': n.get('enabled') != 'false',
                              'selected': n.get('selected') == 'true', 'b': tuple(int(v) for v in m.groups())})
            return nodes
        log('ui dump failed, attempt', attempt + 1)
        time.sleep(2)
    return []


# Direction marks the app puts around names (round 15: a tab's title), invisible on screen: not part of what is read.
BIDI_MARKS = re.compile('[\u200e\u200f\u202a-\u202e\u2066-\u2069]')


def ui_texts(nodes):
    return [x for x in ((n['text'] or n['desc']).strip() for n in nodes) if x]


def find(nodes, *labels, exact=False):
    for label in labels:
        low = label.lower()
        for n in nodes:
            if n['b'][2] <= n['b'][0] or n['b'][3] <= n['b'][1]:
                continue  # a row in the middle of a layout has no place yet: run 51466705892 tapped "Delete All Proxies" at (0, 0)
            for v in (n['text'], n['desc']):
                v = (v or '').strip().lower()
                if v and (v == low if exact else low in v):
                    return n
    return None


def center(n):
    x1, y1, x2, y2 = n['b']
    return (x1 + x2) // 2, (y1 + y2) // 2


def tap_timed(n):
    x, y = center(n)
    ms, _ = shell_timed(f'input tap {x} {y}')
    return ms


_anr_files = set()


def collect_anr(where, dialog=False):
    """Saves the ANR traces Android wrote (/data/anr, read as root: the google_apis image has su) that are new, with
    the main thread's stack in the results. With dialog=True (Telegram's own "isn't responding" seen) and no trace
    file readable, a bugreport is taken instead, which holds them."""
    names = [x.strip() for x in shell('su 0 ls /data/anr 2>/dev/null').split() if x.strip().startswith('anr_')]
    new = [n for n in names if n not in _anr_files]
    for n in new:
        _anr_files.add(n)
        text = shell(f'su 0 cat /data/anr/{n}', timeout=90)
        os.makedirs(os.path.join(OUT, 'anr'), exist_ok=True)
        with open(os.path.join(OUT, 'anr', n + '.txt'), 'w', encoding='utf-8') as f:
            f.write(text)
        m = re.search(r'Cmd line: (\S+)', text)
        if m and not m.group(1).startswith(PKG):  # the emulator's launcher, while it booted (run 51466508963): not this test's subject
            RESULTS.setdefault('foreign_anr', []).append({'where': where, 'file': n, 'process': m.group(1)})
            log('ANR of another app:', m.group(1), 'at', where)
            continue
        main = re.search(r'\n"main"[^\n]*\n(?:.*\n){0,60}?\n', text + '\n\n')
        APP_ANRS.append({'where': where, 'file': n, 'process': m.group(1) if m else None,
                         'main': (main.group(0).strip().splitlines()[:45] if main else None)})
        log('ANR trace saved:', n, 'process', m.group(1) if m else '?', 'at', where)
    if dialog and not new:
        path = os.path.join(OUT, 'bugreport')
        r = adb('bugreport', path, timeout=400)
        APP_ANRS.append({'where': where, 'file': None, 'bugreport': r.returncode == 0})
        log('Telegram ANR dialog, no trace file readable: bugreport', 'saved' if r.returncode == 0 else 'failed')


def handle_app_anr(nodes):
    """Telegram's own "isn't responding": its traces are saved, then Wait (the step it happened in fails)."""
    for n in nodes:
        t = (n['text'] or '').strip()
        if t.endswith("isn't responding") and 'Telegram' in t:
            log('Telegram is not responding:', repr(t))
            collect_anr('dialog: ' + t, dialog=True)
            w = find(nodes, 'Wait', exact=True)
            if w:
                tap_timed(w)
            return True
    return False


def dismiss_foreign_anr(nodes):
    """Another app's "... isn't responding" dialog (Pixel Launcher on a loaded API 33 emulator, run 48362844907) is not
    this test's subject: Wait, and it is recorded (RESULTS['foreign_anr']). One about Telegram is left alone, so an
    app freeze fails the run where it happens instead of being waved away."""
    for n in nodes:
        t = (n['text'] or '').strip()
        if t.endswith("isn't responding") and 'Telegram' not in t:
            w = find(nodes, 'Wait', exact=True)
            if w:
                log('system dialog of another app:', repr(t), '-> Wait')
                RESULTS.setdefault('foreign_anr', []).append(t)
                tap_timed(w)
                return True
    return False


def tap_label(*labels, attempts=4, wait=2.0, name=None, exact=False):
    for a in range(attempts):
        nodes = ui_nodes()
        if dismiss_foreign_anr(nodes) or handle_app_anr(nodes):
            time.sleep(1.5)
            nodes = ui_nodes()
        n = find(nodes, *labels, exact=exact)
        if n:
            ms = tap_timed(n)
            log('tapped', repr(n['text'] or n['desc']), 'at', center(n))
            return ms
        log('not found yet:', labels, '| screen:', ui_texts(nodes)[:25])
        time.sleep(wait)
    if name:
        screenshot(name + '-notfound')
    return None


def view(link):
    q = "'" + link.replace("'", "'\\''") + "'"
    out = shell(f'am start -W -a android.intent.action.VIEW -d {q} -n {PKG}/{ACTIVITY}', timeout=60)
    if 'Error' in out:
        log('am start error:', out.strip()[:300])


# ---------------------------------------------------------------- app state

def read_prefs():
    """(device ms, mainconfig.xml text) read in one shell call. A whole file: run 51471563148 read 4095 bytes of one that
    this driver had just written."""
    for _ in range(6):
        ms, xml = shell_timed(f'run-as {PKG} cat shared_prefs/mainconfig.xml', timeout=60)
        if xml.rstrip().endswith('</map>') or '<map />' in xml:
            return ms, xml
        time.sleep(0.7)
    log('mainconfig.xml not readable:', len(xml), 'characters', xml.strip()[:200])
    return ms, xml


def pref(xml, kind, name):
    m = re.search(r'<%s name="%s"(?: value="([^"]*)")?\s*/?>(?:([^<]*)</%s>)?' % (kind, re.escape(name), kind), xml)
    if not m:
        return None
    v = m.group(1) if m.group(1) is not None else (m.group(2) or '')
    return v.replace('&amp;', '&').replace('&lt;', '<').replace('&gt;', '>').replace('&quot;', '"').replace('&#39;', "'")


def current_proxy(xml):
    return {'enabled': pref(xml, 'boolean', 'proxy_enabled') == 'true', 'ip': pref(xml, 'string', 'proxy_ip'),
            'port': pref(xml, 'int', 'proxy_port'), 'secret': pref(xml, 'string', 'proxy_secret')}


def proxy_key(p):
    return f"{p.get('ip')}:{p.get('port')}:{(p.get('secret') or '')[:6]}"


def key_of_identity(identity):
    t, server, port, user, pw, secret = identity.split('|')
    return proxy_key({'ip': server, 'port': port, 'secret': secret})


_dump_n = [0]


def dump_state(xml, tag):
    _dump_n[0] += 1
    path = os.path.join(OUT, 'state', f'{_dump_n[0]:03d}-{tag}.xml')
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(xml)
    r = subprocess.run(['java', '-cp', DUMP_CP, 'DumpState', path], capture_output=True, timeout=60)
    try:
        return json.loads(r.stdout.decode('utf-8'))
    except ValueError:
        log('DumpState failed:', r.stderr.decode('utf-8', 'replace')[:500])
        return {'present': False}


def the_list(state):
    for l in state.get('lists', []):
        if l.get('sourceType') == 'url':
            return l
    return None


def link_of(identity):
    t, server, port, user, pw, secret = identity.split('|')
    if t != 'mtproto':
        return None
    return 'tg://proxy?server=%s&port=%s&secret=%s' % (urllib.parse.quote(server, safe=''), port, secret)


# ---------------------------------------------------------------- logcat

class Logcat:
    def __init__(self, name='logcat.txt'):
        adb('logcat', '-c')
        self.path = os.path.join(OUT, name)
        self.f = open(self.path, 'wb')
        self.proc = subprocess.Popen(['adb', 'logcat', '-v', 'threadtime', '-v', 'epoch'], stdout=self.f,
                                     stderr=subprocess.DEVNULL)

    def lines_since(self, ms, pattern):
        """(epoch ms, line) of every line at or after ms that matches pattern."""
        self.f.flush()
        out = []
        rx = re.compile(pattern)
        with open(self.path, 'rb') as f:
            for raw in f:
                line = raw.decode('utf-8', 'replace').rstrip('\n')
                m = re.match(r'\s*(\d+)\.(\d{3})\s', line)
                if not m:
                    continue
                t = int(m.group(1)) * 1000 + int(m.group(2))
                if t >= ms and rx.search(line):
                    out.append((t, line))
        return out

    def close(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self.f.close()


# The account the user sees. The debug build logs a connection state for four account slots (run 50843164384: lines of
# account0-3), and the last line of any of them is not what the screen says.
STATE_RX = r'account0: .*connection state (\d) -> (\d)'


def wait_connected(lc, since, timeout=40):
    end = time.time() + timeout
    while time.time() < end:
        hits = lc.lines_since(since, STATE_RX)
        if hits and re.search(STATE_RX, hits[-1][1]).group(2) == '3':
            return hits[-1][0]
        time.sleep(1)
    return None


# ---------------------------------------------------------------- scenarios

def setup(lc_holder):
    device_ms()  # picks the clock format before any timed call
    step('device', abilist=shell('getprop ro.product.cpu.abilist').strip(),
         bridge=shell('getprop ro.dalvik.vm.native.bridge').strip(),
         android=shell('getprop ro.build.version.release').strip(), size=shell('wm size').strip())
    m = re.search(r'(\d+)x(\d+)', shell('wm size'))
    if m:
        SCREEN[0], SCREEN[1] = int(m.group(1)), int(m.group(2))
    apks = sorted(glob.glob(os.path.join(APK_DIR, '**', '*.apk'), recursive=True))
    if not apks:
        raise RuntimeError('no APK in ' + APK_DIR)
    r = adb('install', '-r', '-g', apks[0], timeout=300)
    out = (r.stdout + r.stderr).decode('utf-8', 'replace').strip()
    APK_PATH[0] = apks[0]
    step('install', apk=os.path.basename(apks[0]), output=out[-300:])
    if 'Success' not in out:
        raise RuntimeError('install failed: ' + out[-300:])
    # Until round 23 every list was tested by itself while the proxy screen was open; now it is a choice (REVIEW R258), and these scenarios are about "All lists".
    # The app's own choice, the open list only: AUTO_TEST=0, and ci/mock's `autotest`.
    if os.environ.get('AUTO_TEST', '1') != '0':
        shell(f"run-as {PKG} sh -c 'mkdir -p shared_prefs'")
        push_prefs('mainconfig', b"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n<int name=\"proxy_auto_test\" value=\"1\" />\n</map>\n")
    lc = Logcat()
    lc_holder.append(lc)
    t0 = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    connected = wait_connected(lc, t0, timeout=60)
    engine = bool(lc.lines_since(t0, r'engine (connection state|sessions|temporary key|proxy check)'))
    screenshot('01-launch')
    step('launch', connected_after_ms=(connected - t0) if connected else None, engine_mode=engine)
    tapped = tap_label('Start Messaging', attempts=5, name='02-intro')
    time.sleep(4)
    screenshot('02-login')
    step('start-messaging', tapped=tapped is not None)
    return lc


def sheet_button(nodes):
    """The sheet's main button (ButtonWithCounterView: class Button, no text for accessibility)."""
    buttons = [x for x in nodes if x['cls'] == 'android.widget.Button' and x['clickable']]
    return buttons[-1] if buttons else None


def add_list():
    t0 = device_ms()
    view(LIST_LINK)
    tapped = None
    for _ in range(20):  # the sheet downloads the list first (M4, PLAN §3.4): wait for "N proxies · from host"
        time.sleep(1.5)
        nodes = ui_nodes()
        texts = ui_texts(nodes)
        if any('proxies' in x and 'from' in x for x in texts):
            screenshot('03-add-list-sheet')
            b = sheet_button(nodes)
            if b is not None:
                tapped = tap_timed(b)
            break
        if any(x == 'Add List' for x in texts):  # a build before the sheet: the dialog
            screenshot('03-add-list-alert')
            tapped = tap_label('Add List', name='03-add-list')
            break
    else:
        screenshot('03-add-list-nothing')
    result = {'tapped': tapped is not None}
    deadline = time.time() + 120
    state = {}
    while time.time() < deadline:
        ms, xml = read_prefs()
        state = dump_state(xml, 'add')
        lst = the_list(state)
        if lst and lst.get('members'):
            result.update(ok=True, ms_after_tap=ms - tapped if tapped else None, proxies=len(lst['members']),
                          title=lst.get('title') or lst.get('providerTitle'))
            break
        texts = ui_texts(ui_nodes())
        bad = [t for t in texts if "Can't add" in t or 'Can’t add' in t]
        if bad:
            result.update(ok=False, error=bad[0])
            break
        time.sleep(3)
    screenshot('04-add-list-result')
    step('add-list', **result)
    return state if result.get('ok') else None


def connect_link(link, name):
    view(link)
    time.sleep(2.5)
    screenshot(name)
    nodes = ui_nodes()
    n = find(nodes, 'Connect Proxy')
    if n is None:
        # ButtonWithCounterView exposes no text (Button class only): the sheet's only Button.
        buttons = [x for x in nodes if x['cls'] == 'android.widget.Button' and x['clickable']]
        n = buttons[-1] if buttons else None
    if n is None:
        log('Connect Proxy button not found; screen:', ui_texts(nodes)[:30])
        return None
    return tap_timed(n)


def open_proxy_screen():
    nodes = ui_nodes()
    w, h = SCREEN
    # Round 15: 22% of the height, not 15%: on a 720 x 1280 screen the button's centre is at about 17% (run
    # 49443227539: "proxy button not found" on the small screen; the app showed it).
    cands = [n for n in nodes if n['clickable'] and n['cls'].endswith('ImageView')
             and center(n)[0] > w * 0.75 and center(n)[1] < h * 0.22]
    if not cands:
        log('proxy button not found; screen:', ui_texts(nodes)[:30])
        screenshot('05-no-proxy-button')
        return None
    return tap_timed(sorted(cands, key=lambda n: -center(n)[0])[0])


def scenario_sweep(state, lc):
    lst = the_list(state)
    members = [m['id'] for m in lst['members']]
    first_link = next((link_of(i) for i in members if link_of(i)), None)
    t_connect = connect_link(first_link, '05-connect-first')
    time.sleep(3)
    screenshot('05-login-with-proxy')
    t0 = open_proxy_screen()
    if t0 is None:
        step('sweep', ok=False, error='proxy screen not opened')
        return state
    rec = start_recording('sweep', 180)
    timeline = []
    deadline = time.time() + 12 * 60
    shot = 0
    while True:
        ms, xml = read_prefs()
        state = dump_state(xml, 'sweep')
        prox = state.get('proxies', {})
        done = [i for i in members if prox.get(i, {}).get('lastCheckAt', 0) >= t0]
        ok = [i for i in done if prox[i]['lastOkAt'] == prox[i]['lastCheckAt'] and prox[i]['latency'] >= 0]
        timeline.append({'t': ms - t0, 'checked': len(done), 'ok': len(ok)})
        log(f'sweep +{(ms - t0) / 1000:.1f}s: checked {len(done)}/{len(members)}, ok {len(ok)}')
        if (ms - t0) // 15000 >= shot and shot < 12:
            screenshot(f'06-sweep-{shot:02d}')
            shot += 1
        if len(done) == len(members) or time.time() > deadline:
            break
        time.sleep(5)
    time.sleep(4)  # the scheduler saves 3 s after its last result
    ms, xml = read_prefs()
    state = dump_state(xml, 'sweep-final')
    stop_recording(rec, 'sweep')
    screenshot('07-sweep-done')
    prox = state.get('proxies', {})
    times = sorted(prox[i]['lastCheckAt'] - t0 for i in members if prox.get(i, {}).get('lastCheckAt', 0) >= t0)
    oks = [i for i in members if prox.get(i, {}).get('lastCheckAt', 0) >= t0
           and prox[i]['lastOkAt'] == prox[i]['lastCheckAt'] and prox[i]['latency'] >= 0]
    lat = sorted(prox[i]['latency'] for i in oks)

    def pct(p):
        return times[min(len(times) - 1, int(len(times) * p))] if times else None
    checks = lc.lines_since(t0, r'engine proxy check')
    step('sweep', ok=len(times) == len(members), proxies=len(members), checked=len(times), working=len(oks),
         first_result_ms=times[0] if times else None, p50_ms=pct(0.5), p90_ms=pct(0.9),
         all_ms=times[-1] if len(times) == len(members) else None,
         latency_ms={'min': lat[0], 'median': lat[len(lat) // 2], 'max': lat[-1]} if lat else None,
         engine_check_log_lines=len(checks), connect_first_tap=t_connect is not None, timeline=timeline)
    return state


def best_working(state, exclude=()):
    lst = the_list(state)
    prox = state.get('proxies', {})
    now = device_ms()
    good = []
    for m in lst['members']:
        p = prox.get(m['id'])
        if p and p['lastOkAt'] == p['lastCheckAt'] and p['latency'] >= 0 and link_of(m['id']) and m['id'] not in exclude:
            good.append((p['latency'], now - p['lastCheckAt'], m['id']))
    good.sort()
    return good


def rotation_on():
    """Auto-switch lives in SharedConfig's own file (userconfing.xml), not in mainconfig.xml."""
    out = shell(f'run-as {PKG} cat shared_prefs/userconfing.xml')
    return pref(out, 'boolean', 'proxyRotationEnabled') == 'true', pref(out, 'int', 'proxyRotationTimeout')


AUTO_SWITCH = 'Auto-switch proxies'


def autoswitch_cell(nodes):
    """The Auto-switch row: round 12 makes it Telegram's notification row, described as "title\nvalue" (the widest
    node that starts with its title); before, a switch row."""
    best = None
    for n in nodes:
        d = n['desc'] or n['text'] or ''
        if d.startswith(AUTO_SWITCH) and (best is None or n['b'][2] - n['b'][0] > best['b'][2] - best['b'][0]):
            best = n
    return best


def autoswitch_value(nodes=None):
    n = autoswitch_cell(ui_nodes() if nodes is None else nodes)
    d = (n['desc'] or '') if n else ''
    return d.split('\n', 1)[1] if '\n' in d else None


def tap_autoswitch(on_switch):
    """Round 12: the row's switch (its end) turns it on or off; the rest of the row opens its menu."""
    n = autoswitch_cell(ui_nodes())
    if n is None:
        return None
    x1, y1, x2, y2 = n['b']
    x = x2 - 60 if on_switch != RTL[0] else x1 + (x2 - x1) // 3
    if RTL[0] and on_switch:
        x = x1 + 60
    ms, _ = shell_timed(f'input tap {x} {(y1 + y2) // 2}')
    return ms


def ensure_rotation_on():
    if rotation_on()[0]:
        return True
    for a in range(3):
        nodes = ui_nodes()
        n = autoswitch_cell(nodes)
        if n:
            if '\n' in (n['desc'] or ''):
                tap_autoswitch(True)  # round 12: its switch, at the end of the row
            else:
                tap_timed(n)
            time.sleep(1.5)
            if rotation_on()[0]:
                return True
        else:
            log('Auto-switch row not found; screen:', ui_texts(nodes)[:30])
        time.sleep(2)
    return False


def wait_switch(from_key, t0, timeout_s=180):
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        ms, xml = read_prefs()
        cur = current_proxy(xml)
        if proxy_key(cur) != from_key:
            return ms, cur
        time.sleep(1)
    return None, None


APP_RX = r'proxy lists: (is it dead\?|connection to the proxy dropped|the proxy is down|auto-switch|check |kept, still|nothing answers; looked|nothing answers: a list)'


def app_events(lc, t0, until=None):
    """The app's own auto-switch and check log lines since t0, as (ms after t0, text)."""
    out = []
    for t, line in lc.lines_since(t0, APP_RX):
        if until is not None and t > until:
            break
        out.append((t - t0, line[line.index('proxy lists: ') + len('proxy lists: '):][:120]))
    return out


def current_key():
    return proxy_key(current_proxy(read_prefs()[1]))


def connect_good(lc, best_id, name):
    """Makes the best proxy the current one and waits until it is connected; returns ms it took, or None."""
    if current_key() == key_of_identity(best_id):
        return 0
    t = connect_link(link_of(best_id), name)
    c = wait_connected(lc, t, 40) if t else None
    return (c - t) if c and t else None


def scenario_failover(state, lc):
    results = {}
    good = best_working(state)
    if not good:
        step('failover', ok=False, error='no working proxy after the sweep')
        return state
    rot = ensure_rotation_on()
    screenshot('08-rotation-on')
    index = rotation_on()[1]
    step('rotation', on=rot, timeout_index=index)
    after = 1_000 * {'0': 5, '1': 10, '2': 15, '3': 30, '4': 60}.get(str(index), 5)
    best_id = good[0][2]
    s, server, port, _, _, secret = best_id.split('|')
    variants = [('blackhole', 'tg://proxy?server=%s&port=443&secret=%s' % (BLACKHOLE, BLACKHOLE_SECRET)),
                ('down-then-down', 'tg://proxy?server=%s&port=443&secret=%s' % (BLACKHOLE, BLACKHOLE_SECRET)),
                ('wrong-secret', 'tg://proxy?server=%s&port=%s&secret=%s' % (
                    urllib.parse.quote(server, safe=''), port,
                    secret[:2] + ('1' if secret[2] == '0' else '0') + secret[3:]))]
    for name, broken in variants:
        # Start from a working, connected proxy, so the broken one is a change from Connected to Connecting.
        start_ms = connect_good(lc, best_id, f'09-{name}-good')
        time.sleep(3)
        t0 = connect_link(broken, f'10-{name}-broken')
        if t0 is None:
            results[name] = {'ok': False, 'error': 'broken proxy not connected'}
            continue
        if name == 'down-then-down':
            # R122: a second broken proxy chosen while the connection is already down must get its own timeout.
            time.sleep(3)
            t0 = connect_link('tg://proxy?server=%s&port=444&secret=%s' % (BLACKHOLE, BLACKHOLE_SECRET), f'10-{name}-second')
            if t0 is None:
                results[name] = {'ok': False, 'error': 'second broken proxy not connected'}
                continue
        rec = start_recording(f'failover-{name}', 90)
        time.sleep(1.5)
        broken_key = current_key()
        t_switch, cur = wait_switch(broken_key, t0, 180)
        time.sleep(2)
        stop_recording(rec, f'failover-{name}')
        screenshot(f'11-{name}-after')
        states = [(t - t0, re.search(STATE_RX, l).group(0)) for t, l in lc.lines_since(t0 - 1000, STATE_RX)]
        # The check of a proxy chosen on this screen ends 10 s after the choice (REVIEW R207: with the timeout of 5 s it was left only
        # after 21 s for a while, and nothing here said so).
        r = {'ok': t_switch is not None and t_switch - t0 <= after + 9_000, 'start_connected_ms': start_ms,
             'switch_ms': (t_switch - t0) if t_switch else None,
             'switched_to': proxy_key(cur) if cur else None, 'state_changes': states[:16],
             'app_log': app_events(lc, t0, (t_switch + 3000) if t_switch else None)[:40]}
        if cur:
            ranked = best_working(dump_state(read_prefs()[1], f'failover-{name}'))
            r['switched_to_rank'] = next((k for k, g in enumerate(ranked) if key_of_identity(g[2]) == proxy_key(cur)), None)
            r['working_candidates'] = len(ranked)
        results[name] = r
        log('failover', name, json.dumps(r)[:600])
    step('failover', ok=all(v['ok'] for v in results.values()), **results)
    return dump_state(read_prefs()[1], 'failover-end')


def swipe_up():
    w, h = SCREEN
    shell(f'input swipe {w // 2} {int(h * 0.8)} {w // 2} {int(h * 0.25)} 400')
    time.sleep(1.5)


def scroll_safely(times):
    """Scrolls the list down, and can never tap a row. `input swipe` can: when the app needs longer for the first touch than the swipe lasts, no movement is
    sent, and what is left is a tap (private runs p101 to p104, round 23: a chat was opened, and once a choice was made in its menu). A script for monkey has
    every movement in it, whatever the app does. Returns monkey's last words."""
    w, h = SCREEN
    body = ''.join(f'Drag({w * .5:.0f},{h * .78:.0f},{w * .5:.0f},{h * .3:.0f},12)\nUserWait(350)\n' for _ in range(times))
    script = f'type= raw events\ncount= {times * 15}\nspeed= 1.0\nstart data >>\n{body}'
    subprocess.run(['adb', 'shell', 'cat > /data/local/tmp/scroll.txt'], input=script.encode(), timeout=60)
    return shell('monkey -f /data/local/tmp/scroll.txt 1 2>&1 | tail -3', timeout=120).strip()


def swipe_up_small():
    """A short, slow swipe (a quarter of the screen): every bubble of the card preview is wholly on screen in some dump.
    Run 50759631316: one swipe_up (more than half the screen, with its fling) went from the forward's bubble cut at the
    bottom to the same bubble cut at the top, after R177's longer list links made the posts above it taller. The
    screenshots showed its card (ADD PROXY LIST); the driver never saw the bubble whole."""
    w, h = SCREEN
    shell(f'input swipe {w // 2} {int(h * 0.7)} {w // 2} {int(h * 0.45)} 1200')
    time.sleep(1.2)


def texts_now():
    return ui_texts(ui_nodes())


def bulletin_box(name, tries=4, seconds=0):
    """The dark box of a bulletin near the bottom edge (light theme), looked for in raw pictures (so many, and for at least
    so long); the last one is kept.
    A short bulletin stays 1.5 s, and one screen dump can take longer: in run 51439537776 the dumps missed "Saved to My
    Proxies" (the proxy was saved) and "3 links copied" (74c-copied.png shows it)."""
    found, end = False, time.time() + seconds
    while not found and (tries > 0 or time.time() < end):
        tries -= 1
        raw = adb('exec-out', 'screencap', timeout=30).stdout
        if len(raw) < 1000:
            continue
        w, h = struct.unpack('<II', raw[:8])
        head, x, run, best = len(raw) - w * h * 4, int(w * 0.93), 0, 0
        for y in range(h - 450, h - 150):
            r, g, b = raw[head + 4 * (y * w + x):head + 4 * (y * w + x) + 3]
            run = run + 1 if 70 <= r <= 130 and 70 <= g <= 135 and 70 <= b <= 140 else 0
            best = max(best, run)
        found = best >= 60
    screenshot(name)
    return found


def seen_soon(pred, seconds=6.0):
    """Polls the screen right after an action: a bulletin stays about 1.5 s (seen in run 48124481675's video)."""
    end = time.time() + seconds
    while time.time() < end:
        hit = next((x for x in ui_texts(ui_nodes()) if pred(x)), None)
        if hit is not None:
            return hit
    return None


def expect_texts(found, names):
    """Which of names appear (as a substring) on screen now."""
    t = texts_now()
    for n in names:
        found[n] = any(n.lower() in x.lower() for x in t)
    return t


def tab_node(nodes, label):
    """A tab of the proxy screen (ViewPagerFixed.TabsView: its title, with the count, is its content description)."""
    low = label.lower()
    for n in nodes:
        d = (n['desc'] or '').replace('\u00a0', ' ').strip().lower()
        if d and low in d and not n['text'] and n['b'][3] - n['b'][1] < 260:
            return n
    return None


def tab_count(n):
    m = re.search(r'(\d+)$', (n['desc'] or '').strip()) if n else None
    return int(m.group(1)) if m else None


def selected_tab(nodes):
    return next(((n['desc'] or '').replace('\u00a0', ' ') for n in nodes if n.get('selected') and n['desc'] and not n['text']), None)


STATUS_TEXTS = ('Connected', 'Connecting...', 'Available', 'Unavailable', 'Checking...')


def switch_checked(nodes, label):
    """The checked state of a Telegram switch row (TextCheckCell: a Switch whose description starts with its text)."""
    n = next((n for n in nodes if n['cls'].endswith('Switch') and (n['desc'] or n['text'] or '').split('\n')[0] == label), None)
    return None if n is None else n['checked']


def first_status_below(nodes, anchor_text):
    """The status line ("Connected", "Available"...) of the first proxy row under the row that shows anchor_text."""
    a = next((n for n in nodes if anchor_text in (n['text'] or n['desc'] or '')), None)
    if a is None:
        return None
    rows = sorted((n for n in nodes if n['b'][1] >= a['b'][3] and (n['text'] or '').split(' \u00b7 ')[-1] in STATUS_TEXTS),
                  key=lambda n: n['b'][1])
    return rows[0]['text'] if rows else None


def tap_tab(label, name=None, attempts=4):
    for _ in range(attempts):
        n = tab_node(ui_nodes(), label)
        if n is not None:
            tap_timed(n)
            log('tapped tab', repr(n['desc']), 'at', center(n))
            time.sleep(1.8)
            return n
        time.sleep(1.5)
    if name:
        screenshot(name + '-notfound')
    return None


def long_press_tab(label):
    n = tab_node(ui_nodes(), label)
    if n is not None:
        long_press(n)
    return n


def swipe_page(to_next=True):
    """A horizontal swipe on the page, under the tabs: the next tab, or the one before."""
    w, h = SCREEN
    y = int(h * 0.75)
    if to_next != RTL[0]:
        shell(f'input swipe {int(w * 0.85)} {y} {int(w * 0.15)} {y} 250')
    else:
        shell(f'input swipe {int(w * 0.15)} {y} {int(w * 0.85)} {y} 250')
    time.sleep(1.8)


def page_to_top():
    w, h = SCREEN
    for _ in range(4):
        shell(f'input swipe {w // 2} {int(h * 0.3)} {w // 2} {int(h * 0.9)} 150')
        time.sleep(0.4)
    time.sleep(1)


PING_RX = re.compile(r'^\d+ ms$')


def scenario_ui(state, lc):
    """M4, R125: the proxy screen's tabs (one per list), a list's tab and its card, the tab menu, "+ New List"."""
    found, r = {}, {}
    time.sleep(6)  # the list's rows re-sort once the checks are done (R21)
    nodes = ui_nodes()
    screenshot('20-tabs-top')
    tabs = {k: tab_node(nodes, k) for k in ('My Proxies', 'Raydikalx Top 100', 'New List')}
    r['tabs'] = {k: (v['desc'] if v else None) for k, v in tabs.items()}
    for k, v in tabs.items():
        found['tab ' + k] = v is not None
    r['list_tab_count'] = tab_count(tabs['Raydikalx Top 100'])
    r['initial_tab'] = selected_tab(nodes)
    rec = start_recording('tabs', 175)
    tap_tab('Raydikalx Top 100', name='21-no-list-tab')
    page_to_top()
    screenshot('21-list-tab')
    t = expect_texts(found, ['proxies', 'online', 'githubusercontent.com', 'updated', 'Update', 'Test All', 'Share', 'to the fastest'])
    # Round 13: the Sort pill says "By speed" and is described "Sort: By speed" (a node shows its text first).
    found['Sort pill'] = any((n['desc'] or '').startswith('Sort: ') for n in ui_nodes())
    r['card_stats'] = next((x for x in t if 'proxies' in x and 'online' in x), None)
    r['card_source'] = next((x for x in t if 'githubusercontent.com' in x), None)
    # R136: the host, then when it was updated, whole (a long host gives way at its start, never the time)
    found['card source host · updated'] = re.search(r'githubusercontent\.com · updated (just now|\d+ (min|h|d) ago)$', r['card_source'] or '') is not None
    r['ping_chips'] = len([x for x in t if PING_RX.match(x)])
    found['ping at the row end'] = r['ping_chips'] > 0
    r['selected_after_tap'] = selected_tab(ui_nodes())
    before = current_key()
    if tap_label('Connect to the fastest', attempts=2) is not None:
        time.sleep(3)
        r['before'] = before
        r['after'] = current_key()
        ranked = best_working(dump_state(read_prefs()[1], 'ui-fastest'))
        r['after_rank'] = next((k for k, g in enumerate(ranked) if key_of_identity(g[2]) == r['after']), None)
        screenshot('22-connected-fastest')
        first = None
        for _ in range(8):  # R137: once the connection is up and no check runs, the proxy in use comes first
            first = first_status_below(ui_nodes(), 'to the fastest')
            if first and first.endswith('Connected'):
                break
            time.sleep(1.5)
        r['first_row_after_connect'] = first
        found['proxy in use first'] = bool(first) and first.endswith('Connected')
        screenshot('22b-in-use-first')
    if tap_label('Sort: By speed', 'Sort: List order', attempts=2, exact=True) is not None:  # round 13: the pill
        time.sleep(1.2)
        screenshot('23-sort-menu')
        expect_texts(found, ['By speed', 'List order'])
        if tap_label('List order', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            screenshot('23b-list-order')
            r['sort_desc_after'] = next((n['desc'] for n in ui_nodes() if (n['desc'] or '').startswith('Sort: ')), None)
    if tap_label('Share', attempts=2, exact=True) is not None:
        time.sleep(1.2)
        screenshot('24-share-menu')
        expect_texts(found, ['Share List Link', 'Share working proxies'])
        if tap_label('Share List Link', attempts=2, exact=True) is not None:
            time.sleep(2.5)
            screenshot('24b-share-chooser')
            r['shared_link'] = next((x for x in texts_now() if 'proxy?list=' in x), None)
            found['shared list link'] = bool(r['shared_link']) and r['shared_link'].startswith('https://t.me/proxy?list=https%3A%2F%2F')
            # R177: it starts with the list and carries one of the list's proxies that answered (clients without lists
            # open that proxy, not the username "proxy"); the first such one in the list's order, if the saved state
            # has caught up with the checks (information only).
            q = urllib.parse.parse_qsl(urllib.parse.urlsplit(r['shared_link'] or '').query)
            r['shared_link_keys'] = [k for k, _ in q]
            carried = dict(q)
            st = dump_state(read_prefs()[1], 'ui-share')
            lst = the_list(st) or {}
            prox = st.get('proxies', {})
            ident = 'mtproto|%s|%s|||%s' % (carried.get('server'), carried.get('port'), carried.get('secret'))
            members = [m['id'] for m in lst.get('members', [])]
            answered = [i for i in members if (prox.get(i) or {}).get('lastOkAt')]
            r['carried_rank_among_answered'] = answered.index(ident) if ident in answered else None
            found['shared list link carries a proxy that answered'] = (r['shared_link_keys'][:2] == ['list', 'name']
                                                                      and r['shared_link_keys'][2:] == ['server', 'port', 'secret']
                                                                      and carried.get('list') == lst.get('sourceValue')
                                                                      and ident in answered)
            shell('input keyevent KEYCODE_BACK')
            time.sleep(1.5)
    if tap_label('Update', attempts=2, exact=True) is not None:
        r['updating_seen'] = 'Updating...' in texts_now()  # information only: a 304 may answer before the dump
        r['update_bulletin'] = seen_soon(lambda x: 'up to date' in x or 'updated ·' in x or 'Proxies:' in x, 6)
        screenshot('25-update')
        r['card_source_after_update'] = next((x for x in texts_now() if 'githubusercontent.com' in x), None)
        found['updated just now'] = (r['card_source_after_update'] or '').endswith('updated just now')  # R135
        if tap_label('Update', attempts=1, exact=True) is not None:  # R135: no "already running" when none runs
            r['second_update_busy_seen'] = seen_soon(lambda x: 'already running' in x, 4)
            screenshot('25b-update-again')
    for _ in range(3):
        swipe_up()
    nodes = ui_nodes()
    screenshot('26-tabs-pinned')
    lt = tab_node(nodes, 'Raydikalx Top 100')
    r['pinned_tab_top'] = lt['b'][1] if lt else None
    found['tabs pinned under the header'] = lt is not None and lt['b'][1] < SCREEN[1] * 0.2
    w, h = SCREEN
    for _ in range(14):
        shell(f'input swipe {w // 2} {int(h * 0.85)} {w // 2} {int(h * 0.15)} 120')
        time.sleep(0.3)
    time.sleep(1.5)
    screenshot('27-list-end')
    expect_texts(found, ['Remove List'])
    swipe_page(to_next=False)
    t_settle = time.time()
    for _ in range(8):  # a busy screen may still be paging: read My Proxies once its tab is the selected one
        if (selected_tab(ui_nodes()) or '').startswith('My Proxies'):
            break
        time.sleep(0.5)
    r['my_proxies_settle_s'] = round(time.time() - t_settle, 1)
    screenshot('28-my-proxies-tab')
    expect_texts(found, ['Add Proxy'])
    r['selected_after_swipe'] = selected_tab(ui_nodes())
    r['my_ping_chips'] = len([x for x in texts_now() if PING_RX.match(x)])
    found['ping on My Proxies rows'] = r['my_ping_chips'] > 0  # R138
    found['swipe to My Proxies'] = (r['selected_after_swipe'] or '').startswith('My Proxies')
    # "+ New List": a list of one's own, then its tab menu: Edit List (the list's settings screen, R140), Remove.
    if tap_tab('New List', name='29-no-new-tab') is not None:
        screenshot('29-new-list-menu')
        expect_texts(found, ['Add Proxy List', 'Create a List'])
        if tap_label('Create a List', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            shell('input text Temp%sList')
            time.sleep(1)
            tap_label('Create', attempts=2, exact=True)
            time.sleep(3)
            screenshot('30-new-list-tab')
            nodes = ui_nodes()
            r['new_tab'] = (tab_node(nodes, 'Temp List') or {}).get('desc')
            r['new_tab_selected'] = (selected_tab(nodes) or '').startswith('Temp List')
            expect_texts(found, ['No proxies yet', 'Your own list'])
    if long_press_tab('Temp List') is not None:
        screenshot('31-tab-menu')
        t = texts_now()
        r['tab_menu'] = [x for x in t if x in ('Update Now', 'Share', 'Edit List', 'Remove List')]
        if tap_label('Edit List', attempts=2, exact=True) is not None:  # R140: the list's settings screen
            time.sleep(2)
            screenshot('32-edit-list')
            fields = [n for n in ui_nodes() if n['cls'].endswith('EditText')]
            r['edit_fields'] = len(fields)
            if fields:
                tap_timed(fields[0])  # the name
                time.sleep(0.8)
                shell('input keyevent KEYCODE_MOVE_END')
                for _ in range(12):
                    shell('input keyevent KEYCODE_DEL')
                tap_label('Save', attempts=2, exact=True)  # empty for a list of one's own: refused, the screen stays
                time.sleep(1.5)
                r['empty_name_refused'] = 'Edit List' in texts_now()
                screenshot('32a-empty-name-refused')
                shell('input text Temp%sTwo')
                time.sleep(1)
                tap_label('Save', attempts=2, exact=True)
                time.sleep(2.5)
            renamed = tab_node(ui_nodes(), 'Temp Two')
            r['renamed_tab'] = (renamed or {}).get('desc')
            r['renamed'] = renamed is not None
            screenshot('32-renamed-tab')
        if long_press_tab('Temp Two') is not None and tap_label('Remove List', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            screenshot('33-remove-confirm')
            tap_label('Remove List', attempts=2, exact=True)
            time.sleep(2.5)
            screenshot('34-removed-tab')
            nodes = ui_nodes()
            r['removed_tab_gone'] = tab_node(nodes, 'Temp Two') is None
            r['selected_after_remove'] = selected_tab(nodes)
    # "Add Proxy List" with a link of a list already added: the sheet's "Open List" shows its tab.
    tap_tab('My Proxies')
    if tap_tab('New List') is not None and tap_label('Add Proxy List', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        url = list_url()
        shell("input text '" + url.replace("'", "") + "'")
        time.sleep(1)
        if tap_label('Next', attempts=2) is not None:
            time.sleep(3)
            screenshot('35-existing-list-sheet')
            nodes = ui_nodes()
            r['existing_sheet'] = [x for x in ui_texts(nodes) if 'already' in x][:2]
            b = sheet_button(nodes)
            if b is not None:
                tap_timed(b)
                time.sleep(2.5)
                screenshot('36-opened-from-sheet')
                r['open_list_selected'] = (selected_tab(ui_nodes()) or '').startswith('Raydikalx Top 100')
    # The url list's tab menu has Update Now.
    if long_press_tab('Raydikalx Top 100') is not None:
        screenshot('37-url-tab-menu')
        r['url_tab_menu'] = [x for x in texts_now() if x in ('Update Now', 'Share', 'Edit List', 'Remove List')]
        shell('input keyevent KEYCODE_BACK')
        time.sleep(1)
    stop_recording(rec, 'tabs')
    # Dark theme (Telegram follows the system on Android 10+).
    shell('cmd uimode night yes')
    time.sleep(4)
    tap_tab('Raydikalx Top 100')
    page_to_top()
    screenshot('38-dark-list-tab')
    tap_tab('My Proxies')
    screenshot('39-dark-my-proxies')
    shell('cmd uimode night no')
    time.sleep(3)
    tap_tab('Raydikalx Top 100')
    r['found'] = found
    r['missing'] = [k for k, v in found.items() if not v]
    flags = [r.get(k) for k in ('new_tab_selected', 'removed_tab_gone', 'open_list_selected', 'empty_name_refused', 'renamed')]
    step('ui', ok=not r['missing'] and all(f is True for f in flags), **r)
    return state


def shows_address(shown, addr):
    """Whether a row's second line shows this host:port: whole, or shortened in its middle (round 15, R168: the
    status stays whole and the address gives way, "exp.proxy.digital…istance.dog:443")."""
    shown = (shown or '').strip()
    if shown == addr:
        return True
    head, sep, tail = shown.partition('\u2026')
    return bool(sep and head and tail) and len(head) + len(tail) < len(addr) and addr.startswith(head) and addr.endswith(tail)


def long_press(n):
    x, y = center(n)
    shell(f'input swipe {x} {y} {x} {y} 900')
    time.sleep(1.5)


ADDR_RX = re.compile(r'^[A-Za-z0-9.-]+:\d+$')


def first_list_proxy_row(nodes):
    """The first proxy row of a list's tab with an address for its title: below "Connect to the fastest"."""
    top = next((n['b'][3] for n in nodes if 'to the fastest' in (n['text'] or '')), None)
    if top is None:
        return None
    # Once the page is scrolled its tabs stay at the top, and the rows go under them: a finger on such a row lands on the tabs (runs lab859, lab885: no menu).
    bar = tab_node(nodes, 'New List') or tab_node(nodes, 'My Proxies')
    under = [n for n in nodes if ADDR_RX.match((n['text'] or '').strip()) and n['b'][1] > top]
    free = [n for n in under if not bar or n['b'][1] >= bar['b'][3]]
    if free != under:
        log('rows under the tabs, which end at', bar['b'][3], ':', [(n['text'], n['b'][1]) for n in under if n not in free][:4])
    return free[0] if free else None


def scenario_menu(state, lc):
    """M4 part 3: H1 (a proxy link's name and channel), H7 (Rename, Pin, Copy Link on a list proxy)."""
    r = {}
    # H1: a named proxy link (an existing list proxy, so it connects): title, "via @channel", name kept.
    good = best_working(state)
    if good:
        named = link_of(good[0][2]) + '&name=Test%20Amsterdam&channel=Raydikalx'
        view(named)
        time.sleep(2.5)
        screenshot('30-named-link-sheet')
        t = texts_now()
        r['h1_title'] = any(x == 'Test Amsterdam' for x in t)
        r['h1_via'] = any(x == 'via @Raydikalx' for x in t)
        b = sheet_button(ui_nodes())
        if b is not None:
            tap_timed(b)
            time.sleep(3)
        tap_tab('My Proxies')
        page_to_top()
        screenshot('31-named-proxy-row')
        t = texts_now()
        r['h1_row_name'] = any(x == 'Test Amsterdam' for x in t)
        r['h1_row_address'] = any(' · ' in x and ':' in x.split(' · ')[0] for x in t)
    # H7: the menu of a list proxy, on the list's tab.
    tap_tab('Raydikalx Top 100')
    page_to_top()
    nodes = ui_nodes()
    row = first_list_proxy_row(nodes)
    if row is None:
        for _ in range(2):
            swipe_up()
            nodes = ui_nodes()
            row = first_list_proxy_row(nodes)
            if row is not None:
                break
    r['h7_row'] = row['text'] if row else None
    if row is not None:
        r['h7_row_at'] = row['b'][1]
        long_press(row)
        screenshot('32-proxy-menu')
        t = texts_now()
        r['h7_menu'] = {k: any(k == x for x in t) for k in ('Rename', 'Pin', 'Share Link', 'Copy Link')}
        if tap_label('Rename', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            shell('input text My%sFast%sOne')
            time.sleep(1)
            screenshot('33-rename-dialog')
            tap_label('Save', attempts=2, exact=True)
            time.sleep(2.5)
            screenshot('34-renamed')
            t = texts_now()
            r['h7_renamed'] = any(x == 'My Fast One' for x in t)
            # Round 16: the line may shorten a long address in its middle (R168): "exp.proxy.digital…istance.dog:443"
            # (run 49522081035 renamed such a row; the check wanted the whole address and failed).
            r['h7_address_kept'] = any(shows_address(x.split(' · ')[0], row['text']) for x in t if ' · ' in x)
            nodes = ui_nodes()
            renamed = next((n for n in nodes if (n['text'] or '') == 'My Fast One'), None)
            if renamed is not None:
                long_press(renamed)
                if tap_label('Pin', attempts=2, exact=True) is not None:
                    r['pin_bulletin_seen'] = seen_soon(lambda x: 'Pinned' in x) is not None  # information only
                    screenshot('35-pinned')
                    time.sleep(1)
                    pins = [k for k, v in dump_state(read_prefs()[1], 'menu-pinned').get('proxies', {}).items() if v.get('pinned')]
                    r['h7_pinned_saved'] = len(pins) == 1
                    # Round 12: a pinned row moves to the top of its list, and the list scrolls there: find it again.
                    time.sleep(1.5)
                    renamed = next((n for n in ui_nodes() if (n['text'] or '') == 'My Fast One'), renamed)
                long_press(renamed)
                if tap_label('Copy Link', attempts=2, exact=True) is not None:
                    time.sleep(0.3)
                    screenshot('36-copied')
                    # The copied text itself: pasted into the "Add Proxy List" field (KEYCODE_PASTE) and read back.
                    if tap_tab('New List') is not None and tap_label('Add Proxy List', attempts=2, exact=True) is not None:
                        time.sleep(1.5)
                        shell('input keyevent 279')
                        time.sleep(1)
                        pasted = [x for x in texts_now() if 'server=' in x]
                        r['h7_copied_link'] = pasted[0] if pasted else None
                        r['h7_copy_has_name'] = bool(pasted) and 'name=My%20Fast%20One' in pasted[0]
                        screenshot('37-pasted')
                        tap_label('Cancel', attempts=2, exact=True)
    flags = [v for k, v in r.items() if isinstance(v, bool) and not k.endswith('_seen')] + [v for v in (r.get('h7_menu') or {}).values()]
    step('menu', ok=bool(flags) and all(flags), **r)
    return state


PERF_BASE = 'https://raw.githubusercontent.com/0xRadikal/Telegram-Android/proxy-lists-emulator/.github/emulator/lists/'


def perf_link(i):
    return 'tg://proxy?list=' + urllib.parse.quote(PERF_BASE + 'perf-%d.txt' % i, safe='')


def add_via_sheet(link, name):
    """Opens a list link and taps the sheet's button once the preview is there; True if the list count grew."""
    before = len([l for l in dump_state(read_prefs()[1], name + '-before').get('lists', []) if l.get('sourceType') == 'url'])
    view(link)
    for _ in range(20):
        time.sleep(1.5)
        nodes = ui_nodes()
        if any('proxies' in x and 'from' in x for x in ui_texts(nodes)):
            b = sheet_button(nodes)
            if b is not None:
                tap_timed(b)
            break
    for _ in range(20):
        time.sleep(1.5)
        after = len([l for l in dump_state(read_prefs()[1], name).get('lists', []) if l.get('sourceType') == 'url'])
        if after > before:
            return True
    return False


def gfx():
    out = shell(f'dumpsys gfxinfo {PKG}')
    stats = {}
    for key in ('Total frames rendered', 'Janky frames', '50th percentile', '90th percentile', '95th percentile', '99th percentile'):
        m = re.search(re.escape(key) + r': ([^\n]+)', out)
        stats[key] = m.group(1).strip() if m else None
    return stats


def fling(times):
    w, h = SCREEN
    for direction in ('up', 'down'):
        for _ in range(times):
            if direction == 'up':
                shell(f'input swipe {w // 2} {int(h * 0.8)} {w // 2} {int(h * 0.2)} 150')
            else:
                shell(f'input swipe {w // 2} {int(h * 0.2)} {w // 2} {int(h * 0.8)} 150')
            time.sleep(0.4)


def fresh_app(lc, name):
    """A clean app: data cleared, launched again, before login as before."""
    shell(f'pm clear {PKG}')
    # pm clear also revokes the runtime permissions that install -g granted: without them the login screen asks
    # for phone permissions, and that system dialog covers the sheet (run 48067679093). Granted again the same way.
    r0 = adb('install', '-r', '-g', APK_PATH[0], timeout=300)
    log('reinstall after pm clear:', (r0.stdout + r0.stderr).decode('utf-8', 'replace').strip()[-60:])
    time.sleep(2)
    t = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    wait_connected(lc, t, 60)
    tap_label('Start Messaging', attempts=5, name=name)
    time.sleep(4)


def scenario_perf(state, lc):
    """M4 quality: 1000 proxies (5 lists of 200, SPEC limits) without lag; the screen without lists (no tabs, R125);
    the dark theme of the new screens."""
    lst = the_list(state) if state else None
    plain_link = link_of(lst['members'][0]['id']) if lst and lst.get('members') else None
    fresh_app(lc, '40-perf-intro')
    r = {}
    # Baseline: Telegram's own long list (the country picker, about 230 rows), on this emulator, measured the same
    # way. The emulator draws in software (SwiftShader) and translates ARM code: only a comparison says anything.
    if tap_label('United States', 'Country', attempts=3) is not None:
        time.sleep(2.5)
        screenshot('39-baseline-countries')
        shell(f'dumpsys gfxinfo {PKG} reset')
        fling(15)
        r['baseline_country_list'] = gfx()
        shell('input keyevent KEYCODE_BACK')
        time.sleep(1.5)
    # No lists yet: no tabs, the screen people know, with "Add Proxy List" and "Create a List" (R125).
    if plain_link:
        connect_link(plain_link, '40a-plain-connect')  # the proxy button needs a proxy
        time.sleep(3)
        if open_proxy_screen() is not None:
            time.sleep(3)
            nodes = ui_nodes()
            screenshot('40a-no-lists')
            r['no_lists_tabs'] = tab_node(nodes, 'My Proxies') is not None
            for _ in range(2):
                swipe_up()
            screenshot('40b-no-lists-bottom')
            t = texts_now()
            r['no_lists_rows'] = [x for x in t if x in ('Add Proxy', 'Add Proxy List', 'Create a List')]
            shell('input keyevent KEYCODE_BACK')
            time.sleep(2)
        # Clean again: that proxy would leave room for only 999, and a list is added whole or not at all (cap 1000).
        fresh_app(lc, '40c-perf-intro')
    r['added'] = [add_via_sheet(perf_link(i), f'perf-add-{i}') for i in range(1, 6)]
    state = dump_state(read_prefs()[1], 'perf-added')
    url_lists = [l for l in state.get('lists', []) if l.get('sourceType') == 'url']
    r['lists'] = len(url_lists)
    r['proxies'] = len({m['id'] for l in url_lists for m in l.get('members', [])})
    first = the_list(state)['members'][0]['id']
    connect_link(link_of(first), '40-perf-connect')  # the proxy button needs a proxy; these never answer
    time.sleep(3)
    t_open = open_proxy_screen()
    r['screen_opened'] = t_open is not None
    time.sleep(8)
    nodes = ui_nodes()
    screenshot('40-perf-tabs')
    r['perf_tabs'] = [n['desc'] for n in nodes if n['desc'] and not n['text'] and 'Perf list' in n['desc']]
    t_tab = device_ms()
    if tap_tab('Perf list 1') is not None:
        # The sweep of the 1000 runs now: the card shows how far it is ("Checking… N/200") while checks are pending.
        r['perf_card_checking'] = next((x for x in texts_now() if x.startswith('Checking')), None)
        r['checks_around_tab'] = len(lc.lines_since(t_tab - 5000, r'engine proxy check'))
        screenshot('40d-perf-list-checking')
        time.sleep(3)
        shell(f'dumpsys gfxinfo {PKG} reset')
        t_fling = device_ms()
        fling(15)
        r['list_tab_200'] = gfx()
        r['checks_during_fling'] = len(lc.lines_since(t_fling, r'engine proxy check'))
        screenshot('41-perf-list-scrolled')
        page_to_top()
        shell(f'dumpsys gfxinfo {PKG} reset')
        for k in range(8):
            swipe_page(to_next=k < 4)
        r['tab_swipes'] = gfx()
        r['tab_after_swipes'] = selected_tab(ui_nodes())
    mem = shell(f'dumpsys meminfo {PKG}')
    m = re.search(r'TOTAL PSS:\s+(\d+)', mem) or re.search(r'TOTAL\s+(\d+)', mem)
    r['total_pss_kb'] = int(m.group(1)) if m else None
    # Dark theme: Telegram follows the system on Android 10+ (Theme: AUTO_NIGHT_TYPE_SYSTEM by default).
    shell('cmd uimode night yes')
    time.sleep(4)
    screenshot('42-dark-tabs')
    tap_tab('Perf list 2')
    screenshot('43-dark-list-tab')
    view(perf_link(1))
    time.sleep(3)
    screenshot('44-dark-sheet')
    shell('input keyevent KEYCODE_BACK')
    shell('cmd uimode night no')
    time.sleep(2)
    janky = [r.get(k, {}).get('Janky frames') for k in ('baseline_country_list', 'list_tab_200', 'tab_swipes')]
    step('perf', ok=all(r['added']) and r['lists'] == 5 and r['proxies'] >= 1000 and r['screen_opened'] and r['perf_tabs']
         and r.get('no_lists_tabs') is False, janky=janky, **r)
    return state


def first_page_proxy_row(nodes):
    """The first proxy row with an address for its title under a list's card (below the Sort pill, round 13)."""
    top = next((n['b'][3] for n in nodes if (n['desc'] or '').startswith('Sort: ')), 0)
    return next((n for n in nodes if ADDR_RX.match((n['text'] or '').strip()) and n['b'][1] > top), None)


VALUE_RX = re.compile(r'^[A-Za-z0-9.-]+:\d+ · ')


def first_my_proxy_row(nodes):
    """A proxy of My Proxies (Telegram's own rows): its address as the title, or a name over "address · status"."""
    return next((n for n in nodes if ADDR_RX.match((n['text'] or '').strip()) or VALUE_RX.match((n['text'] or '').strip())), None)


def scenario_manual(state, lc):
    """M4, H8: a list of one's own, as a tab: make it, add from a list proxy's menu and from My Proxies, take one out."""
    r = {}
    if tap_tab('New List', name='50-no-new-tab') is not None and tap_label('Create a List', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        shell('input text Favorites')
        time.sleep(1)
        screenshot('50-create-list')
        tap_label('Create', attempts=2, exact=True)
        r['created_bulletin_seen'] = seen_soon(lambda x: 'Favorites created' in x) is not None  # information only
        time.sleep(1)
        screenshot('51-list-created')
        t = texts_now()
        r['empty_hint'] = any(x.startswith('No proxies yet') for x in t)
        r['favorites_selected'] = (selected_tab(ui_nodes()) or '').startswith('Favorites')
    # From a list proxy's menu.
    tap_tab('Raydikalx Top 100')
    page_to_top()
    nodes = ui_nodes()
    row = first_list_proxy_row(nodes)
    for _ in range(3):
        if row is not None:
            break
        swipe_up()
        nodes = ui_nodes()
        # The first two may have names (run 52385880534), and then "Connect to the fastest" is out of sight by now.
        row = first_list_proxy_row(nodes) or next((n for n in nodes if ADDR_RX.match((n['text'] or '').strip()) and SCREEN[1] * 0.25 < n['b'][1] < SCREEN[1] * 0.85), None)
    r['menu_row'] = row['text'] if row else None
    if row is not None:
        long_press(row)
        if tap_label('Add to List…', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            screenshot('52-choose-list')
            t = texts_now()
            r['chooser_has_new'] = any(x == 'New List…' for x in t)
            r['chooser_title_plain'] = 'Add to List' in t  # R135: the dialog's title, without the menu item's "…"
            if tap_label('Favorites', attempts=2, exact=True) is not None:
                r['added_bulletin_seen'] = seen_soon(lambda x: x == 'Added to Favorites') is not None  # information only
                screenshot('53-added')
    # Several at once, from My Proxies' selection mode (Telegram's own long press there).
    tap_tab('My Proxies')
    page_to_top()
    my_row = first_my_proxy_row(ui_nodes())
    r['my_row'] = my_row['text'] if my_row else None
    if my_row is not None:
        long_press(my_row)
        r['my_menu_select'] = tap_label('Select', attempts=2, exact=True) is not None  # round 12: the row menu first
        time.sleep(1)
        screenshot('54-selection')
        # Round 13: Add to List is in the selection's "more" menu.
        if find(ui_nodes(), 'Add to List…', exact=True) is None:
            tap_label('More options', attempts=2, exact=True)
            time.sleep(1.2)
        action = find(ui_nodes(), 'Add to List…', exact=True)
        r['selection_action'] = action is not None
        if action is not None:
            tap_timed(action)
            time.sleep(1.5)
            if tap_label('Favorites', attempts=2, exact=True) is not None:
                r['selection_bulletin_seen'] = seen_soon(lambda x: 'Favorites' in x and ('Added' in x or 'added' in x)) is not None  # information only
                screenshot('55-selection-added')
    # R139: Share from the selection keeps the proxies' names in their links, as the proxy menu's Share does.
    page_to_top()
    rows = [n for n in ui_nodes() if n["b"][1] > SCREEN[1] * 0.2 and any(
        (n['text'] or '').endswith(' \u00b7 ' + st) or (n['text'] or '') == st for st in STATUS_TEXTS)]
    if rows:
        long_press(rows[0])
        tap_label('Select', attempts=2, exact=True)  # round 12: the row menu first
        time.sleep(1)
        for extra in rows[1:3]:
            tap_timed(extra)
            time.sleep(0.8)
        share = find(ui_nodes(), 'Share', exact=True)
        if share is not None:
            tap_timed(share)
            time.sleep(2.5)
            screenshot('55b-selection-share')
            shared = [x for x in texts_now() if 'proxy?' in x]
            r['selection_shared'] = shared[:1]
            r['selection_share_named'] = any('name=' in x for x in shared)
            shell('input keyevent KEYCODE_BACK')
            time.sleep(1.5)
    # The tab of the list holds them now; take one out.
    time.sleep(1)
    tap_tab('Favorites')
    page_to_top()
    nodes = ui_nodes()
    r['favorites_tab'] = (tab_node(nodes, 'Favorites') or {}).get('desc')
    before = tab_count(tab_node(nodes, 'Favorites'))
    r['favorites_has_both'] = before == 2  # one from a list proxy's menu, one from My Proxies' selection
    screenshot('56-favorites-tab')
    target = first_page_proxy_row(nodes)
    r['remove_target'] = target['text'] if target else None
    if target is not None:
        long_press(target)
        if tap_label('Remove from List', attempts=2, exact=True) is not None:
            time.sleep(2)
            screenshot('57-removed-from-list')
            after = tab_count(tab_node(ui_nodes(), 'Favorites'))
            r['count_before_after'] = [before, after]
            r['removed_one'] = before is not None and after == before - 1
    flags = [v for k, v in r.items() if isinstance(v, bool) and not k.endswith('_seen')]
    step('manual', ok=bool(flags) and all(flags), **r)
    return state


def own_link(i):
    """A proxy of one's own that never answers (.invalid): enough to fill My Proxies."""
    return 'tg://proxy?server=own%d.invalid&port=443&secret=dd%s' % (i, '0' * 32)


def scenario_usetoggle(state, lc):
    """R131: with lists and no proxy chosen yet, Use Proxy connects through a list's proxy (it opened the screen for
    typing in a proxy). R132: Delete All in My Proxies leaves the switch on while a list's proxy stays in use.
    R135: a list of one proxy says "1 proxy"."""
    r = {}
    fresh_app(lc, '70-fresh')
    view('tg://proxy?list=' + urllib.parse.quote(PERF_BASE + 'one.txt', safe=''))
    sub = None
    for _ in range(12):
        time.sleep(1.5)
        sub = next((x for x in texts_now() if 'from' in x and 'prox' in x), None)
        if sub:
            break
    screenshot('70-one-proxy-sheet')
    r['one_proxy_subtitle'] = sub
    r['one_proxy_plural'] = bool(sub) and sub.startswith('1 proxy ·')
    shell('input keyevent KEYCODE_BACK')
    time.sleep(1.5)
    r['list_added'] = add_via_sheet(LIST_LINK, 'use-add')
    time.sleep(2)
    r['enabled_before'] = pref(read_prefs()[1], 'boolean', 'proxy_enabled')
    # Before login Telegram shows the proxy button only with a proxy on, or while it cannot connect
    # (LoginActivity.updateProxyButton, after 5 s): lists added and no proxy chosen, so the network is cut for a
    # moment, as on a blocked network, which is where people meet this screen.
    r['airplane'] = airplane(True)
    opened = None
    for _ in range(6):
        time.sleep(2)
        opened = open_proxy_screen()
        if opened is not None:
            break
    airplane(False)
    r['proxy_screen_opened'] = opened is not None
    time.sleep(4)
    nodes = ui_nodes()
    screenshot('71-use-proxy-off')
    r['switch_before'] = switch_checked(nodes, 'Use Proxy')
    tap_label('Use Proxy', attempts=2, exact=True)
    time.sleep(3)
    nodes = ui_nodes()
    screenshot('72-use-proxy-on')
    r['opened_proxy_details'] = 'Proxy Details' in ui_texts(nodes)
    r['switch_after'] = switch_checked(nodes, 'Use Proxy')
    r['enabled_after'] = pref(read_prefs()[1], 'boolean', 'proxy_enabled')
    r['current_after'] = current_key()
    r['use_proxy_ok'] = (not r['opened_proxy_details'] and r['switch_after'] is True and r['enabled_after'] == 'true'
                         and bool(r['current_after']))
    r['tab_after_use_proxy'] = selected_tab(nodes)  # R131: the list of the proxy picked is shown (information)
    if r['opened_proxy_details']:
        shell('input keyevent KEYCODE_BACK')
        time.sleep(1.5)
    # R132: ten proxies of one's own, a list's proxy in use, then Delete All Proxies in My Proxies.
    shell('input keyevent KEYCODE_BACK')
    time.sleep(1.5)
    own = 0
    for i in range(10):
        if connect_link(own_link(i), '73-own-%d' % i) is not None:
            own += 1
        time.sleep(1.5)
    r['own_added'] = own
    open_proxy_screen()
    time.sleep(3)
    tap_tab('Raydikalx Top 100')
    page_to_top()
    # A proxy of the list, not of My Proxies, in use: the first row of its tab (its title is its address).
    row = next((n for n in ui_nodes() if ADDR_RX.match((n['text'] or '').strip()) and n['b'][1] > SCREEN[1] * 0.25), None)
    if row is not None:
        tap_timed(row)
        time.sleep(4)
    r['current_list_proxy'] = current_key()
    r['list_proxy_in_use'] = row is not None and r['current_list_proxy'] != 'None:None:' and 'own' not in r['current_list_proxy']
    tap_tab('My Proxies')
    deleted = False
    for _ in range(5):
        if tap_label('Delete All Proxies', attempts=1, exact=True) is not None:
            time.sleep(1.5)
            screenshot('74-delete-all-confirm')
            deleted = tap_label('Delete', attempts=2, exact=True) is not None
            break
        swipe_up()
    r['delete_all_tapped'] = deleted
    time.sleep(2.5)
    page_to_top()
    nodes = ui_nodes()
    screenshot('75-after-delete-all')
    r['switch_after_delete_all'] = switch_checked(nodes, 'Use Proxy')
    r['enabled_after_delete_all'] = pref(read_prefs()[1], 'boolean', 'proxy_enabled')
    r['current_after_delete_all'] = current_key()
    r['delete_all_ok'] = (deleted and r['switch_after_delete_all'] is True and r['enabled_after_delete_all'] == 'true'
                          and r['current_after_delete_all'] == r['current_list_proxy'])
    # R139: a long list name is shortened on its tab; R130 again: the added list's tab is the highlighted one.
    long_name = 'A list with a very long name that goes on and on for quite a while'
    r['long_list_added'] = add_via_sheet('tg://proxy?list=' + urllib.parse.quote(PERF_BASE + 'one.txt', safe='')
                                         + '&name=' + urllib.parse.quote(long_name, safe=''), 'use-long')
    time.sleep(2)
    nodes = ui_nodes()
    screenshot('76-long-name-tab')
    tab = tab_node(nodes, 'A list with')
    r['long_tab_desc'] = tab['desc'] if tab else None
    r['long_tab_width'] = (tab['b'][2] - tab['b'][0]) if tab else None
    r['long_tab_short'] = bool(tab) and '\u2026' in tab['desc'] and r['long_tab_width'] < SCREEN[0] * 0.75
    r['long_tab_selected'] = (selected_tab(nodes) or '').startswith('A list with')
    step('usetoggle', ok=r['one_proxy_plural'] and r['use_proxy_ok'] and r['delete_all_ok'] and r['long_tab_short']
         and r['long_tab_selected'], **r)
    return state


def press_shot(n, name, hold=0.18):
    """Holds a finger on a row and photographs it while it is down (no long press, no click: cancelled after)."""
    if n is None:
        log('press target not found:', name)
        return False
    x, y = center(n)
    shell(f'input motionevent DOWN {x} {y}')
    time.sleep(hold)
    screenshot(name)
    shell(f'input motionevent CANCEL {x} {y}')
    time.sleep(0.8)
    return True


def scenario_presshold(state, lc):
    """Diagnostic: the pressed look of rows in the sectioned lists (owner's phone: a band above the card), Telegram's
    own rows next to ours, and the tab strip with four tabs (owner's phone: the first tab cut at the edge)."""
    r = {}
    tap_tab('Raydikalx Top 100')
    page_to_top()
    r['fastest_seen'] = seen_soon(lambda x: 'to the fastest' in x, 60) is not None
    page_to_top()
    nodes = ui_nodes()
    screenshot('80-before-press')
    r['fastest_row'] = press_shot(find(nodes, 'to the fastest'), '81-press-fastest')
    r['use_proxy_row'] = press_shot(find(nodes, 'Use Proxy', exact=True), '82-press-use-proxy')
    row = next((n for n in nodes if ADDR_RX.match((n['text'] or '').strip()) and n['b'][1] > SCREEN[1] * 0.3), None)
    r['proxy_row'] = press_shot(row, '83-press-proxy-row', hold=0.12)
    shell('input keyevent KEYCODE_BACK')  # in case a long press opened the menu
    time.sleep(1)
    tap_tab('My Proxies')
    page_to_top()
    nodes = ui_nodes()
    my = next((n for n in nodes if ADDR_RX.match((n['text'] or '').strip())), None)
    r['my_row'] = press_shot(my, '84-press-my-proxies-row', hold=0.12)
    shell('input keyevent KEYCODE_BACK')
    time.sleep(1)
    r['add_proxy_row'] = press_shot(find(ui_nodes(), 'Add Proxy', exact=True), '85-press-add-proxy')
    # Four tabs, as on the owner's phone: a short list of one's own between My Proxies and the list.
    if tap_tab('New List') is not None and tap_label('Create a List', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        shell('input text fr')
        time.sleep(0.8)
        tap_label('Create', attempts=2, exact=True)
        time.sleep(2.5)
    tap_tab('Raydikalx Top 100')
    time.sleep(2)
    screenshot('86-four-tabs-list-selected')
    tap_tab('My Proxies')
    time.sleep(2)
    screenshot('87-four-tabs-my-selected')
    step('presshold', ok=True, **r)
    return state


def scenario_tapanim(state, lc):
    """Diagnostic for the owner's phone (animations on there, off in these runs until now): the frames right after a
    real tap on "Connect to the fastest" and on a proxy row, in the light and the dark theme, on video."""
    r = {}
    tap_tab('Raydikalx Top 100')
    page_to_top()
    r['fastest_seen'] = seen_soon(lambda x: 'to the fastest' in x, 60) is not None
    page_to_top()
    rec = start_recording('tapanim', 60, size='1080x2340', bitrate=8000000)
    time.sleep(1.5)
    for theme in ('light', 'dark'):
        if theme == 'dark':
            shell('cmd uimode night yes')
            time.sleep(4)
        n = find(ui_nodes(), 'to the fastest')
        r['fastest_tap_' + theme] = n is not None
        if n is not None:
            tap_timed(n)
            time.sleep(3)
        nodes = ui_nodes()
        row = next((x for x in nodes if ADDR_RX.match((x['text'] or '').strip()) and x['b'][1] > SCREEN[1] * 0.45), None)
        r['row_tap_' + theme] = row is not None
        if row is not None:
            tap_timed(row)
            time.sleep(3)
        screenshot('88-after-taps-' + theme)
    stop_recording(rec, 'tapanim')
    shell('cmd uimode night no')
    time.sleep(2)
    step('tapanim', ok=True, **r)
    return state


def type_text(text, chunk=30):
    """Types text in pieces. In a field where the keyboard composes words, one long `input text` lost its end: 100 of
    173 characters arrived in run 48277643647 (91-paste-links.png), and the app rightly found the one complete link."""
    for i in range(0, len(text), chunk):
        shell("input text '" + text[i:i + chunk].replace(' ', '%s') + "'")
        time.sleep(0.4)


def type_exactly(i, text):
    """Types text into the i-th field of a form, and again until it is there whole: the keyboard composes words, and of a
    secret of 32 characters 18 arrived (run 51604471795)."""
    for chunk in (6, 4, 2):
        field = [x for x in ui_nodes() if x['cls'].endswith('EditText')][i]
        tap_timed(field)
        time.sleep(0.6)
        shell('input keyevent KEYCODE_MOVE_END ' + 'KEYCODE_DEL ' * (len(field['text'] or '') + 2))
        for k in range(0, len(text), chunk):
            shell("input text '" + text[k:k + chunk] + "'; input keyevent KEYCODE_MOVE_END")
            time.sleep(0.25)
        time.sleep(0.5)
        if ([x for x in ui_nodes() if x['cls'].endswith('EditText')][i]['text'] or '').strip() == text:
            return True
    return False


def mine_state():
    """The list called Mine, and My Proxies, from the app's own saved state."""
    st = dump_state(read_prefs()[1], 'listedit')
    mine = next((l for l in st.get('lists', []) if l.get('title') == 'Mine'), None)
    my = next((l for l in st.get('lists', []) if l.get('id') == 'my'), None)
    return mine, my


def mine_state_when(pred, seconds):
    """mine_state() once pred(mine, my) holds, or the last one read after `seconds` (a download takes its time)."""
    end = time.time() + seconds
    while True:
        mine, my = mine_state()
        if pred(mine, my) or time.time() > end:
            return mine, my
        time.sleep(1.5)


def hosts(l):
    return [m.get('id', '').split('|')[1] for m in (l or {}).get('members', [])]


def same_connection(a, b):
    return a['enabled'] == b['enabled'] and (not a['enabled'] or proxy_key(a) == proxy_key(b))


def restore_connection(before, name):
    """Puts back the connection a step changed (Telegram's proxy form connects to a proxy it adds): the same proxy,
    by its link, or no proxy. True when the saved settings match `before` again."""
    if same_connection(current_proxy(read_prefs()[1]), before):
        return True
    if before['enabled'] and before.get('ip'):
        q = f"server={before['ip']}&port={before['port']}"
        connect_link(f"tg://proxy?{q}&secret={before['secret']}" if before.get('secret') else f"tg://socks?{q}", name)
    else:
        tap_tab('My Proxies')
        page_to_top()
        tap_label('Use Proxy', attempts=2, exact=True)
    time.sleep(2)
    return same_connection(current_proxy(read_prefs()[1]), before)


def scenario_listedit(state, lc):
    """R140-R142: a list of one's own filled by pasted links (words around them), then given a link: it becomes a
    subscription and the proxies added by hand move to My Proxies; its updates set to every 15 minutes and auto-switch
    off; "Connect to the fastest" there at once; "Switch to the fastest" under Auto-switch."""
    r = {}
    if tap_tab('New List') is not None and tap_label('Create a List', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        shell('input text Mine')
        time.sleep(0.8)
        tap_label('Create', attempts=2, exact=True)
        time.sleep(2.5)
    page_to_top()
    r['mine_tab'] = (tab_node(ui_nodes(), 'Mine') or {}).get('desc')
    zeros = '0' * 32
    links = ['tg://proxy?server=mine1.invalid&port=443&secret=dd' + zeros, 'tg://proxy?server=mine2.invalid&port=444&secret=dd' + zeros]
    for attempt in range(2):  # R141: two links in words, as in a forwarded message
        if tap_label('Add Proxy', attempts=2, exact=True) is None:
            break
        time.sleep(1.2)
        screenshot('90-add-proxy-menu')
        r['add_menu'] = [x for x in texts_now() if x in ('Paste Links', 'Enter Manually')]
        if tap_label('Paste Links', attempts=2, exact=True) is None:
            break
        time.sleep(1.5)
        type_text('two ' + links[0] + ' and ' + links[1])
        time.sleep(1)
        field = next((n for n in ui_nodes() if n['cls'].endswith('EditText')), None)
        r['paste_field_chars'] = len((field or {}).get('text') or '')
        r['paste_typed_whole'] = all(x in ((field or {}).get('text') or '') for x in links)
        screenshot('91-paste-links')
        if r['paste_typed_whole']:
            tap_label('Add', attempts=2, exact=True)
            r['links_added_seen'] = seen_soon(lambda x: 'added to Mine' in x, 5)  # information only
            time.sleep(2)
            break
        tap_label('Cancel', attempts=2, exact=True)  # the typing lost characters (a tool problem): again
        time.sleep(1.5)
    screenshot('92-mine-filled')
    mine, my = mine_state()
    r['mine_members'] = hosts(mine)
    r['pasted_two'] = sorted(r['mine_members']) == ['mine1.invalid', 'mine2.invalid']
    # R141: "Enter Manually" is Telegram's own proxy form; what it saves joins this list, not My Proxies. The form
    # connects to the proxy it adds (as it does from My Proxies), so the connection before is put back afterwards.
    before = current_proxy(read_prefs()[1])
    # On API 33 the emulator process died 0.3-0.8 s after this tap, as Telegram's own proxy form opened, in both runs
    # that got here (48360636112, 48366243697; no app error before it, nothing in the host kernel log): left out there,
    # and said so in the results rather than counted as passed.
    manual_form = os.environ.get('API_LEVEL', '30') != '33'
    if not manual_form:
        r['manual_form'] = 'skipped on API 33 (the emulator dies as the form opens)'
    add = None
    for _ in range(3 if manual_form else 0):  # with the DNS row (R235) it is behind the navigation bar here (run 52185929643)
        add = tap_label('Add Proxy', attempts=1, exact=True)
        if add is not None:
            break
        swipe_up_small()
    if add is not None and tap_label('Enter Manually', attempts=2, exact=True) is not None:
        time.sleep(2)
        fields = [n for n in ui_nodes() if n['cls'].endswith('EditText')]
        r['manual_form_fields'] = len(fields)
        if len(fields) >= 2:
            tap_timed(fields[0])  # Server
            time.sleep(0.8)
            shell('input text mine3.invalid')
            time.sleep(0.8)
            fields = [n for n in ui_nodes() if n['cls'].endswith('EditText')]  # the keyboard may have moved them
            tap_timed(fields[1])  # Port (0 in an empty form; Save stays off until it is not)
            time.sleep(0.8)
            shell('input keyevent KEYCODE_MOVE_END')
            for _ in range(4):
                shell('input keyevent KEYCODE_DEL')
            shell('input text 1080')
            time.sleep(0.8)
            screenshot('92a-enter-manually')
            tap_label('Save', attempts=2, exact=True)
            time.sleep(2.5)
    if manual_form:
        mine, my = mine_state_when(lambda a, b: 'mine3.invalid' in hosts(a), 6)
        r['manual_members'] = hosts(mine)
        r['manual_joined'] = 'mine3.invalid' in r['manual_members'] and 'mine3.invalid' not in hosts(my)
        r['connection_restored'] = restore_connection(before, '92b-restore-connection')
        page_to_top()
        screenshot('92c-mine-three')
    # R140: a link turns it into a subscription; the two added by hand move to My Proxies.
    if tap_label('Edit', attempts=2, exact=True) is not None:
        time.sleep(2)
        fields = [n for n in ui_nodes() if n['cls'].endswith('EditText')]
        if len(fields) >= 2:
            tap_timed(fields[1])
            time.sleep(0.8)
            # In pieces: one long `input text` was cut by the keyboard's word composing (run 50677082642: the field
            # held ".../.github/e", the app saved that and got HTTP 404).
            type_text(PERF_BASE + 'one.txt')
            time.sleep(1)
            r['link_field'] = next((n['text'] for n in ui_nodes() if n['cls'].endswith('EditText') and 'githubusercontent' in (n['text'] or '')), None)
            r['link_typed_whole'] = r['link_field'] == PERF_BASE + 'one.txt'
            screenshot('93-edit-link')
            tap_label('Save', attempts=2, exact=True)
            time.sleep(1)
            # a TextSettingsCell reads as "text\nvalue" (onInitializeAccessibilityNodeInfo); information only
            r['fastest_at_once'] = next((x for x in texts_now() if 'to the fastest\n' in x), None)
    mine, my = mine_state_when(lambda a, b: hosts(a) == ['one.invalid'], 20)
    screenshot('94-mine-subscription')
    r['mine_source'] = (mine or {}).get('sourceType')
    r['mine_members_after'] = hosts(mine)
    my_hosts = hosts(my)
    r['hand_added_kept'] = all(h in my_hosts for h in ['mine1.invalid', 'mine2.invalid'] + (['mine3.invalid'] if manual_form else []))
    r['became_subscription'] = r['mine_source'] == 'url' and r['mine_members_after'] == ['one.invalid']
    # Updates every 15 minutes, and not for auto-switch.
    if tap_label('Edit', attempts=2, exact=True) is not None:
        time.sleep(2)
        screenshot('95-edit-updates')
        r['settings_rows'] = [x for x in texts_now() if x in ('Update automatically', 'Update every', 'Use for auto-switch', 'Update Now', 'Remove List')]
        if tap_label('Update every', attempts=2, exact=True) is not None:
            time.sleep(1.2)
            screenshot('96-intervals')
            tap_label('15 minutes', attempts=2, exact=True)
            time.sleep(1)
        swipe_up()
        tap_label('Use for auto-switch', attempts=2, exact=True)
        time.sleep(0.8)
        tap_label('Save', attempts=2, exact=True)
        time.sleep(2)
    mine, my = mine_state()
    r['mine_settings'] = {k: (mine or {}).get(k) for k in ('autoUpdate', 'updateIntervalMinutes', 'autoSwitch')}
    r['settings_saved'] = r['mine_settings'] == {'autoUpdate': True, 'updateIntervalMinutes': 15, 'autoSwitch': False}
    # "Custom": any number of minutes from 15 to 7 days (5 is refused and the dialog stays); then automatic updates off:
    # the interval stays (greyed out), for when they are turned on again.
    if tap_label('Edit', attempts=2, exact=True) is not None:
        time.sleep(2)
        if tap_label('Update every', attempts=2, exact=True) is not None and tap_label('Custom…', 'Custom', attempts=2, exact=True) is not None:  # 'Custom' before 6c39c2a
            time.sleep(1.5)
            for _ in range(5):
                shell('input keyevent KEYCODE_DEL')
            shell('input text 5')
            time.sleep(0.6)
            tap_label('Done', attempts=2, exact=True)
            time.sleep(1.2)
            r['custom_5_refused'] = any(x.startswith('Minutes between updates') for x in texts_now())
            screenshot('96c-custom-refused')
            shell('input keyevent KEYCODE_DEL')
            shell('input text 45')
            time.sleep(0.6)
            tap_label('Done', attempts=2, exact=True)
            time.sleep(1.2)
            r['custom_row'] = next((x for x in texts_now() if x.startswith('Update every\n')), None)
            r['custom_set'] = r['custom_row'] == 'Update every\n45 minutes'
            screenshot('96d-custom-45')
        tap_label('Update automatically', attempts=2, exact=True)
        time.sleep(0.8)
        screenshot('96b-auto-update-off')
        tap_label('Save', attempts=2, exact=True)
        time.sleep(2)
    mine, my = mine_state()
    r['auto_update_off'] = {k: (mine or {}).get(k) for k in ('autoUpdate', 'updateIntervalMinutes')}
    r['auto_update_off_saved'] = r['auto_update_off'] == {'autoUpdate': False, 'updateIntervalMinutes': 45}
    # (Round 12: "Switch to the fastest" is no longer a row of its own; scenario round12 tests the Auto-switch menu.)
    flags = [r.get(k) for k in ('pasted_two', 'became_subscription', 'hand_added_kept', 'settings_saved',
                                'custom_5_refused', 'custom_set', 'auto_update_off_saved')]
    if manual_form:
        flags += [r.get('manual_joined'), r.get('connection_restored')]
    step('listedit', ok=all(f is True for f in flags), **r)
    return state


def scenario_rtl(state, lc):
    """M4 quality: the new screens right to left. Arabic is a built-in language of Telegram (LocaleController:
    builtIn, isRtl) chosen at start from mainconfig's "language"; the new strings stay English, the layout flips."""
    r = {}
    shell(f'am force-stop {PKG}')
    time.sleep(1)
    xml = read_prefs()[1]
    if '<map' in xml:
        if 'name="language"' in xml:
            xml = re.sub(r'<string name="language">[^<]*</string>', '<string name="language">ar</string>', xml)
        else:
            xml = xml.replace('<map>', '<map>\n    <string name="language">ar</string>', 1)
        w = subprocess.run(['adb', 'shell', f'run-as {PKG} sh -c "cat > shared_prefs/mainconfig.xml"'], input=xml.encode('utf-8'), capture_output=True, timeout=60)
        r['prefs_written'] = w.returncode == 0
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    time.sleep(8)
    screenshot('60-rtl-intro')
    # The start button: the widest clickable text (the intro also offers "Continue in English" in smaller text).
    nodes = [n for n in ui_nodes() if n['clickable'] and n['cls'].endswith('TextView') and n['text']]
    if nodes:
        widest = max(nodes, key=lambda n: (n['b'][2] - n['b'][0]) * (n['b'][3] - n['b'][1]))
        r['start_button'] = widest['text']
        tap_timed(widest)
        time.sleep(4)
    screenshot('61-rtl-login')
    t_open = open_proxy_screen()
    r['screen_opened'] = t_open is not None
    time.sleep(4)
    screenshot('62-rtl-proxy-screen')
    r['texts'] = texts_now()[:16]
    RTL[0] = True
    if tap_tab('Perf list 1') is not None:
        time.sleep(2)
        screenshot('63-rtl-list-tab')
        nodes = ui_nodes()
        my, p1 = tab_node(nodes, 'Perf list 1'), tab_node(nodes, 'Perf list 2')
        r['tabs_right_to_left'] = bool(my and p1 and p1['b'][0] < my['b'][0])
        # Round 13 right to left: the row menu, and the selection (the checkbox at the right, the name moved left).
        # "Select" is Telegram's own string, in Arabic here; it is the item under "Check Now" (ours, English).
        swipe_up()
        rows = visible_rows()
        if rows:
            r['rtl_name_x2'] = sorted({n['b'][2] for n in rows})
            long_press(rows[0])
            screenshot('63c-rtl-row-menu')
            check = find(ui_nodes(), 'Check Now', exact=True)
            if check is not None:
                x, y = center(check)
                shell(f'input tap {x} {y + int(48 * 2.75)}')
                time.sleep(1.2)
                tap_timed(rows[1]) if len(rows) > 1 else None
                time.sleep(1)
                screenshot('63d-rtl-selection')
                r['rtl_name_x2_selecting'] = sorted({n['b'][2] for n in visible_rows()})
                shell('input keyevent KEYCODE_BACK')
                time.sleep(1.2)
                r['rtl_name_x2_after'] = sorted({n['b'][2] for n in visible_rows()})
        swipe_page(to_next=True)
        r['rtl_swipe_selected'] = selected_tab(ui_nodes())
        screenshot('63b-rtl-next-tab')
    # Round 15: the lists uiaudit made (long, Persian names), right to left.
    for i, name in enumerate(UA_NAMES[:3]):
        if tap_tab_scrolling(name[:20], tries=4) is not None:
            page_to_top()
            time.sleep(1.5)
            screenshot('63e-rtl-ua-%d' % i)
    view(perf_link(2))
    time.sleep(3)
    screenshot('64-rtl-sheet')
    shell('input keyevent KEYCODE_BACK')
    step('rtl', ok=r.get('prefs_written', False) and r['screen_opened'], **r)
    return state


def airplane(on):
    """Airplane mode on/off; returns how (or None if it did not take)."""
    want = '1' if on else '0'
    shell('cmd connectivity airplane-mode ' + ('enable' if on else 'disable'))
    time.sleep(1)
    if shell('settings get global airplane_mode_on').strip() == want:
        return 'cmd connectivity'
    shell(f'settings put global airplane_mode_on {want}')
    shell(f'su 0 am broadcast -a android.intent.action.AIRPLANE_MODE --ez state {"true" if on else "false"}')
    time.sleep(1)
    return 'settings+broadcast' if shell('settings get global airplane_mode_on').strip() == want else None


def scenario_blip(state, lc):
    """A working proxy and a short network loss: the app must stay on it (one check of the current proxy at most)."""
    good = best_working(state)
    if not good:
        step('blip', ok=False, error='no working proxy')
        return state
    connect_good(lc, good[0][2], '13-blip-good')
    time.sleep(5)
    before = current_key()
    t0 = device_ms()
    how_on = airplane(True)
    time.sleep(3)
    how_off = airplane(False)
    time.sleep(40)
    after = current_key()
    screenshot('13-blip-after')
    states = [(t - t0, re.search(STATE_RX, l).group(0)) for t, l in lc.lines_since(t0, STATE_RX)]
    step('blip', ok=before == after and how_on is not None, airplane_on=how_on, airplane_off=how_off, before=before,
         after=after, state_changes=states[:16], app_log=app_events(lc, t0)[:30])
    return state


def scenario_sticky(state, lc):
    good = best_working(state)
    if good:
        connect_good(lc, good[0][2], '12-sticky-good')
        time.sleep(5)
    ms, xml = read_prefs()
    start_key = proxy_key(current_proxy(xml))
    t0 = ms
    changes = []
    phases = [('foreground', 300), ('background', 120), ('foreground-again', 60)]
    for phase, secs in phases:
        if phase == 'background':
            shell('input keyevent KEYCODE_HOME')
        elif phase == 'foreground-again':
            shell(f'am start -n {PKG}/{ACTIVITY}')
        end = time.time() + secs
        last = start_key if not changes else changes[-1]['to']
        while time.time() < end:
            ms, xml = read_prefs()
            k = proxy_key(current_proxy(xml))
            if k != last:
                changes.append({'phase': phase, 't_ms': ms - t0, 'from': last, 'to': k})
                log('sticky: proxy changed', changes[-1])
                last = k
            time.sleep(5)
        screenshot(f'12-sticky-{phase}')
    states = [(t - t0, re.search(STATE_RX, l).group(0)) for t, l in lc.lines_since(t0, STATE_RX)]
    ev = app_events(lc, t0)
    step('sticky', ok=not changes, start=start_key, changes=changes, state_changes=states[:40],
         rounds=sum(1 for _, e in ev if e.startswith('auto-switch round (')),
         round_ends=[e for _, e in ev if e.startswith('auto-switch round ended')][:20],
         checks_started=sum(1 for _, e in ev if e.startswith('check ') and 'started' in e))
    return state


SCHED_RX = r'proxy lists: check [0-9a-f]+ started'
CHECKING_RX = re.compile(r'^Checking… (\d+)/(\d+)$')


def sched_checks(lc, since, until=None):
    """Checks the app's own check scheduler started since a device time (ProxyCheckScheduler's debug log)."""
    return len([t for t, _ in lc.lines_since(since, SCHED_RX) if until is None or t <= until])


def card_checking():
    """The list card's "Checking… N/M" as (N, M), or None when it shows its counts."""
    for x in texts_now():
        m = CHECKING_RX.match(x)
        if m:
            return int(m.group(1)), int(m.group(2))
    return None


def visible_rows(nodes=None):
    """Proxy rows (titles that are addresses) of the shown page that a finger can reach, top to bottom: within the
    screen's width, below the tab strip and above the navigation bar. The dump also holds rows under the glass header
    and of the page next to it (run 49172728218: a long press on such a row opened no menu)."""
    nodes = ui_nodes() if nodes is None else nodes
    w, h = SCREEN
    tabs = [n for n in nodes if n['desc'] and not n['text'] and 'My Proxies' in n['desc'].replace('\u00a0', ' ')
            and n['b'][3] - n['b'][1] < 260]
    top = max((n['b'][3] for n in tabs), default=int(h * 0.18))
    out = []
    for n in nodes:
        x1, y1, x2, y2 = n['b']
        if ADDR_RX.match((n['text'] or '').strip()) and x1 >= 0 and x2 <= w and x2 - x1 > 50 and y1 >= top and y2 <= h - 140:
            out.append(n)
    return sorted(out, key=lambda n: n['b'][1])


def row_titles():
    """Proxy rows of a list's tab a finger can reach, top to bottom (titles that are addresses)."""
    rows = visible_rows()
    return [n['text'].strip() for n in rows], rows


def relaunch(lc, name):
    """The app killed and started again (as Android does to a background app); then the proxy screen. Returns the
    device time the screen was opened, or None."""
    shell(f'am force-stop {PKG}')
    time.sleep(2)
    t = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    wait_connected(lc, t, 60)
    time.sleep(2)
    if tap_label('Start Messaging', attempts=2, name=name + '-intro') is not None:
        time.sleep(3)
    return open_proxy_screen()


def failed_since(state, members, t):
    prox = state.get('proxies', {})
    return [i for i in members if prox.get(i, {}).get('lastCheckAt', 0) >= t and prox[i]['lastOkAt'] != prox[i]['lastCheckAt']]


def scenario_evidence(state, lc):
    """Round 12, the owner's reports on the build as it is: (1) leaving the proxy screen and coming back checks the
    proxies again; (2) a proxy pinned while checks run moves away, and one its list drops leaves the list; (3) no
    Delete for a list's proxy; (4) a network loss during checks marks working proxies Unavailable."""
    r = {}
    lst = the_list(state)
    members = [m['id'] for m in lst['members']]
    list_title = 'Raydikalx Top 100'
    # (1) back, 150 s (past the 2-minute reuse), the screen again; then down the whole list.
    shell('input keyevent KEYCODE_BACK')
    time.sleep(150)
    t1 = open_proxy_screen()
    time.sleep(2)
    tap_tab(list_title)
    page_to_top()
    time.sleep(20)
    screenshot('40-back-after-150s')
    r['return_150s_checks_20s'] = sched_checks(lc, t1) if t1 else None
    r['return_150s_card'] = card_checking()
    for _ in range(14):
        swipe_up()
    time.sleep(8)
    r['return_150s_checks_after_scroll'] = sched_checks(lc, t1) if t1 else None
    page_to_top()
    # The app killed in the background and started again (Android does this to apps it needs the memory of).
    shell('input keyevent KEYCODE_BACK')
    time.sleep(2)
    t2 = relaunch(lc, '41-restart')
    time.sleep(2)
    tap_tab(list_title)
    page_to_top()
    time.sleep(6)
    r['restart_card'] = card_checking()
    # Round 12: right after the restart, the rows show their last check (before: all "Unavailable", "No answer").
    t = texts_now()
    r['restart_card_counts'] = next((x for x in t if 'online' in x), None)
    r['restart_rows'] = {k: sum(1 for x in t if x.split(' \u00b7 ')[-1] == k) for k in ('Available', 'Unavailable', 'Checking...')}
    r['restart_fastest'] = next((x for x in t if 'to the fastest' in x), None)
    screenshot('41b-after-restart')
    # (2a) pin while the checks run: the row a little down the list, before and after.
    swipe_up()
    time.sleep(1)
    before, rows = row_titles()
    screenshot('42-before-pin')
    r['rows_before_pin'] = before[:10]
    if len(rows) >= 4:
        target = rows[3]
        r['pinned_title'] = target['text'].strip()
        r['pinned_index_before'] = 3
        long_press(target)
        screenshot('43-menu')
        menu = texts_now()
        r['list_menu_items'] = [x for x in menu if x in ('Connect', 'Rename', 'Pin', 'Unpin', 'Add to List…', 'Add to List',
                                                         'Remove from List', 'Share Link', 'Copy Link', 'Delete')]
        r['list_menu_has_delete'] = 'Delete' in menu  # (3)
        if tap_label('Pin', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            after, _ = row_titles()
            screenshot('44-after-pin')
            r['rows_after_pin'] = after[:10]
            r['pinned_visible_after'] = r['pinned_title'] in after
            r['pinned_index_after'] = after.index(r['pinned_title']) if r['pinned_title'] in after else None
            r['rows_moved'] = sum(1 for i, x in enumerate(before[:len(after)]) if i < len(after) and after[i] != x)
    time.sleep(30)
    r['restart_checks_40s'] = sched_checks(lc, t2) if t2 else None
    # Let that sweep end before the network test.
    end = time.time() + 120
    while time.time() < end and card_checking() is not None:
        time.sleep(4)
    # (4) the list checked again, and the network gone for 20 s in the middle of it. Up to round 11 a restart after
    # 2 minutes checked everything again; from round 12 nothing is checked again for 15 minutes, and Update did it;
    # from round 13 Test All does (Update checks only the new and the stale ones).
    page_to_top()
    if find(ui_nodes(), 'Test All', exact=True) is not None:
        NEW_UI[0] = True  # round 13's card on screen (run 49389745312 ran evidence alone, and this part checked nothing)
    if NEW_UI[0]:
        t3 = device_ms()
        tap_label('Test All', 'Update', attempts=2, exact=True)
    else:
        time.sleep(125)  # every result older than the 2 minutes they are reused for
        shell('input keyevent KEYCODE_BACK')
        time.sleep(2)
        t3 = relaunch(lc, '45-restart2')
        time.sleep(1)
        tap_tab(list_title)
        page_to_top()
    # Into the middle of the checks: since round 14 Test All's 100 checks end in about 6 s (run 49393498784: the last
    # answer 6.0 s after the tap, the cut at 8.1 s, so it hit none), before about a minute.
    time.sleep(1.5 if NEW_UI[0] else 8)
    how = airplane(True)
    t_cut = device_ms()
    screenshot('46-network-off')
    time.sleep(20)
    airplane(False)
    t_back = device_ms()
    end = time.time() + 150
    while time.time() < end and card_checking() is not None:
        time.sleep(4)
    time.sleep(5)
    page_to_top()
    screenshot('47-after-network-loss')
    st = dump_state(read_prefs()[1], 'evidence-netcut')
    failed = failed_since(st, members, t3)
    prox = st.get('proxies', {})
    r['netcut'] = {'airplane': how, 'checked': len([i for i in members if prox.get(i, {}).get('lastCheckAt', 0) >= t3]),
                   'failed': len(failed),
                   'failed_during_cut': len([i for i in failed if t_cut <= prox[i]['lastCheckAt'] <= t_back + 12000]),
                   'second_tries': len(lc.lines_since(t3, r'proxy lists: check [0-9a-f]+ started.*second try')),
                   'checks_started': sched_checks(lc, t3),
                   'card': next((x for x in texts_now() if 'online' in x), None)}
    # (2b) the list drops the pinned proxy: Edit, the link to a list without it, Save.
    pinned_ids = [k for k, v in st.get('proxies', {}).items() if v.get('pinned')]
    r['pinned_saved'] = len(pinned_ids)
    if pinned_ids and tap_label('Edit', attempts=2, exact=True) is not None:
        time.sleep(2)
        fields = [n for n in ui_nodes() if n['cls'].endswith('EditText')]
        if len(fields) >= 2:
            tap_timed(fields[1])
            time.sleep(0.8)
            shell('input keyevent KEYCODE_MOVE_END')
            shell('input keyevent ' + ' '.join(['KEYCODE_DEL'] * 140))  # the list's link, about 90 characters
            time.sleep(0.8)
            type_text(PERF_BASE + 'one.txt')
            time.sleep(1)
            screenshot('48-edit-link')
            r['link_field_after_typing'] = next((n['text'] for n in ui_nodes() if n['cls'].endswith('EditText') and 'one.txt' in (n['text'] or '')), None)
            tap_label('Save', attempts=2, exact=True)
        time.sleep(12)
        st2 = dump_state(read_prefs()[1], 'evidence-dropped')
        lst2 = next((l for l in st2.get('lists', []) if l.get('id') == lst.get('id')), {})
        my = next((l for l in st2.get('lists', []) if l.get('id') == 'my'), {})
        mem = [m['id'] for m in lst2.get('members', [])]
        r['after_drop_list_members'] = len(mem)
        r['pinned_still_in_list'] = all(p in mem for p in pinned_ids)
        r['pinned_moved_to_my_proxies'] = all(p in [m['id'] for m in my.get('members', [])] for p in pinned_ids)
        screenshot('49-after-drop')
    step('evidence', **r)
    return state


NEW_UI = [False]  # the build has round 12's screens (set by scenario round12 / evidence from what is on screen)


def undo_now(shot, title='Proxy deleted'):
    """Right after Delete: a picture of the bulletin, then its text and Undo from one screen read, and Undo at once.
    The bulletin stays 5 s; run 49175320708 waited for the text first and tapped Undo 6 s after Delete, too late.
    Round 15: the picture is taken while the screen is read, not before it (run 49458158103 tapped Undo 5 and 6 s
    after Delete), and an Undo with no size (a copy outside the screen, tapped at (0, 0) there) is not the one."""
    pic = subprocess.Popen(['adb', 'exec-out', 'screencap', '-p'], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    nodes = ui_nodes()
    seen = any((n['text'] or n['desc'] or '').strip() == title for n in nodes)
    undo = find([n for n in nodes if n['b'][2] > n['b'][0] and n['b'][3] > n['b'][1]], 'Undo', exact=True)
    if undo is not None:
        tap_timed(undo)
        log('tapped Undo at', center(undo))
    try:
        data, _ = pic.communicate(timeout=30)
        if data[:4] == b'\x89PNG':
            with open(os.path.join(OUT, shot + '.png'), 'wb') as f:
                f.write(data)
    except subprocess.TimeoutExpired:
        pic.kill()
    return seen, undo is not None


def list_members(state, list_id):
    l = next((x for x in state.get('lists', []) if x.get('id') == list_id), {})
    return [m['id'] for m in l.get('members', [])], l


def scenario_jump(state, lc):
    """The first row of a list is deleted, brought back with Undo, and deleted again, over and over: does the list stay where it is? After the second Delete of run lab973 the
    page was near the list's end. The rows before and after, and a video of each round in which they are others."""
    list_title, out = 'Raydikalx Top 100', []
    for k in range(9):
        tap_tab(list_title)
        page_to_top()
        page_to_top()
        swipe_up()
        time.sleep(1)
        cur = ':'.join(current_key().split(':')[:2])
        titles, rows = row_titles()
        cand = [n for n in rows if (n['text'] or '').strip() != cur]
        if not cand:
            out.append({'k': k, 'error': 'no rows'})
            continue
        title = cand[0]['text'].strip()
        film = f'/sdcard/jump-{k}.mp4'
        rec = subprocess.Popen(['adb', 'shell', f'screenrecord --time-limit 60 --bit-rate 1500000 --size 540x1200 {film}'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(1)
        r = {'k': k, 'title': title, 'before': titles[:4]}
        long_press(cand[0])
        if tap_label('Delete', attempts=2, exact=True) is not None:
            r['bulletin'], r['undo'] = undo_now(f'jump-{k}-bulletin')
            time.sleep(2.5)
            r['after_undo'] = row_titles()[0][:4]
            n = next((x for x in ui_nodes() if (x['text'] or '').strip() == title), None)
            if n is not None:
                long_press(n)
                if tap_label('Delete', attempts=2, exact=True) is not None:
                    time.sleep(1)
                    r['after_delete'] = row_titles()[0][:4]
                    time.sleep(6)
                    r['later'] = row_titles()[0][:4]
        rest = set(titles) - {title}
        r['jumped'] = [key for key in ('after_undo', 'after_delete', 'later') if key in r and not rest & set(r[key])]
        shell('pkill -INT screenrecord')
        time.sleep(1.5)
        rec.wait(timeout=30)
        if r['jumped']:
            adb('pull', film, os.path.join(OUT, f'jump-{k}.mp4'), timeout=60)
        shell(f'rm -f {film}')
        log('jump', k, r['jumped'] or 'no', r.get('later'))
        out.append(r)
    done = [r for r in out if 'later' in r]
    step('jump', ok=bool(done) and not any(r['jumped'] for r in done), rounds=len(done), jumped=[r['k'] for r in done if r['jumped']], anr=len(APP_ANRS), all=out)


def scenario_round12(state, lc):
    """Round 12 on the screen: the one-row Auto-switch and its menu; a pin moves the row to the top of its list and
    the list shows it; Delete (with Undo) on a list's proxy, kept out of the list's updates, and Restore in Edit List;
    My Proxies' rows have the menu too (Select, Delete)."""
    r = {}
    list_title = 'Raydikalx Top 100'
    lst = the_list(state)
    tap_tab('My Proxies')
    page_to_top()
    time.sleep(1)
    nodes = ui_nodes()
    cell = autoswitch_cell(nodes)
    r['row'] = (cell or {}).get('desc')
    NEW_UI[0] = cell is not None and '\n' in (cell.get('desc') or '')
    screenshot('60-autoswitch-row')
    r['old_texts_gone'] = not any(x.startswith('You can') or x.startswith('Also switches') or x == 'Switch to the fastest' for x in ui_texts(nodes))
    was_on = rotation_on()[0]
    if not was_on:
        tap_autoswitch(True)
        time.sleep(1.5)
    r['switch_turns_on'] = rotation_on()[0]
    r['value_on'] = autoswitch_value()
    # The menu: its timeouts and "Prefer the fastest".
    tap_autoswitch(False)
    time.sleep(1.5)
    screenshot('61-autoswitch-menu')
    t = texts_now()
    r['menu'] = [x for x in t if x in ('5 seconds', '10 seconds', '15 seconds', '30 seconds', '1 minute', 'Prefer the fastest')]
    r['menu_caption'] = any(x == 'Switch when the proxy is down for' for x in t)
    if tap_label('5 seconds', attempts=2, exact=True) is not None:
        time.sleep(1.5)
    r['timeout_index'] = rotation_on()[1]
    r['value_5s'] = autoswitch_value()
    tap_autoswitch(False)
    time.sleep(1.5)
    if tap_label('Prefer the fastest', attempts=2, exact=True) is not None:
        time.sleep(1.5)
    r['fastest_pref'] = pref(read_prefs()[1], 'boolean', 'proxy_lists_switch_fastest')
    r['value_fastest'] = autoswitch_value()
    screenshot('62-autoswitch-fastest')
    # The same in the dark theme (the owner's phone): Telegram follows the system's night mode on API 29+.
    shell('cmd uimode night yes')
    time.sleep(4)
    screenshot('62b-autoswitch-dark')
    tap_autoswitch(False)
    time.sleep(1.5)
    screenshot('62c-autoswitch-menu-dark')
    if find(ui_nodes(), '5 seconds', exact=True) is not None:  # Back only closes a menu that is open
        shell('input keyevent KEYCODE_BACK')
        time.sleep(1)
    shell('cmd uimode night no')
    time.sleep(4)
    tap_autoswitch(False)
    time.sleep(1.5)
    tap_label('Prefer the fastest', attempts=2, exact=True)  # back off
    time.sleep(1.5)
    r['fastest_pref_off'] = pref(read_prefs()[1], 'boolean', 'proxy_lists_switch_fastest')
    tap_autoswitch(True)  # the switch: off
    time.sleep(1.5)
    r['switch_turns_off'] = not rotation_on()[0]
    r['value_off'] = autoswitch_value()
    if was_on:
        tap_autoswitch(True)
        time.sleep(1.5)
    # A pin: the row goes to the top of its list, and the list shows it there.
    tap_tab(list_title)
    page_to_top()
    swipe_up()
    time.sleep(1)
    titles, rows = row_titles()
    if len(rows) >= 5:
        target = rows[4]
        r['pin_title'] = target['text'].strip()
        long_press(target)
        if tap_label('Pin', attempts=2, exact=True) is not None:
            time.sleep(2.5)
            screenshot('63-pinned-top')
            after, _ = row_titles()
            r['pinned_first_on_screen'] = bool(after) and after[0] == r['pin_title']
            n = next((x for x in ui_nodes() if (x['text'] or '').strip() == r['pin_title']), None)
            if n is not None:
                long_press(n)
                tap_label('Unpin', attempts=2, exact=True)
                time.sleep(2)
    # Delete, Undo; Delete again: kept out of the list's updates; Restore in Edit List.
    page_to_top()
    swipe_up()
    time.sleep(1)
    st0 = dump_state(read_prefs()[1], 'r12-before-delete')
    before, _ = list_members(st0, lst['id'])
    titles, rows = row_titles()
    cur = ':'.join(current_key().split(':')[:2])  # server:port of the proxy in use (its menu has no Delete)
    cand = [n for n in rows if (n['text'] or '').strip() != cur]
    if cand:
        target = cand[0]
        r['delete_title'] = target['text'].strip()
        long_press(target)
        screenshot('64-menu-delete')
        r['menu_has_delete'] = find(ui_nodes(), 'Delete', exact=True) is not None
        if tap_label('Delete', attempts=2, exact=True) is not None:
            r['deleted_bulletin'], r['undo_tapped'] = undo_now('65-deleted-bulletin')
            time.sleep(2.5)
            after_undo, _ = list_members(dump_state(read_prefs()[1], 'r12-after-undo'), lst['id'])
            r['undo_restored'] = len(after_undo) == len(before)
            n = next((x for x in ui_nodes() if (x['text'] or '').strip() == r['delete_title']), None)
            if n is not None:
                long_press(n)
                if tap_label('Delete', attempts=2, exact=True) is not None:
                    time.sleep(7)  # the bulletin goes
                    st1 = dump_state(read_prefs()[1], 'r12-deleted')
                    after_delete, l1 = list_members(st1, lst['id'])
                    r['deleted_one'] = len(after_delete) == len(before) - 1
                    r['deleted_kept_out'] = l1.get('deleted')
                    page_to_top()
                    if tap_label('Update', attempts=2, exact=True) is not None:
                        time.sleep(15)
                    after_update, l2 = list_members(dump_state(read_prefs()[1], 'r12-after-update'), lst['id'])
                    # The deleted proxy itself: the list's source changes between downloads (run 49292247846: 26
                    # proxies came and 25 went in the minutes between them), so its size says nothing.
                    r['still_out_after_update'] = (bool(after_update) and l2.get('deleted', 0) >= 1
                                                   and not any(addr_of_identity(i) == r['delete_title'] for i in after_update))
                    if tap_label('Edit', attempts=2, exact=True) is not None:
                        time.sleep(2)
                        swipe_up()
                        screenshot('66-restore-row')
                        r['restore_row'] = find(ui_nodes(), 'Restore 1 Deleted Proxy', exact=True) is not None
                        if tap_label('Restore 1 Deleted Proxy', attempts=2, exact=True) is not None:
                            time.sleep(15)
                        shell('input keyevent KEYCODE_BACK')
                        time.sleep(2)
                        if find(ui_nodes(), 'Discard', exact=True) is not None:
                            tap_label('Discard', attempts=1, exact=True)
                            time.sleep(1.5)
                    after_restore, _ = list_members(dump_state(read_prefs()[1], 'r12-restored'), lst['id'])
                    r['restored_back'] = len(after_restore) == len(before)
    # My Proxies: the same menu (Select, Delete). Its proxy may be the one in use, which has no Delete (nor Connect): a
    # second one, of the list, is added first with Paste Links.
    tap_tab('My Proxies')
    page_to_top()
    cur_key = current_key()
    other = next((i for i in [m['id'] for m in lst['members']] if link_of(i) and key_of_identity(i) != cur_key), None)
    if other is not None and tap_label('Add Proxy', attempts=2, exact=True) is not None \
            and tap_label('Paste Links', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        type_text(link_of(other))
        time.sleep(1)
        tap_label('Add', attempts=2, exact=True)
        time.sleep(2.5)
        page_to_top()
        title = '%s:%s' % (other.split('|')[1], other.split('|')[2])
        r['my_added'] = title
        n = next((x for x in visible_rows() if (x['text'] or '').strip() == title), None)
        if n is not None:
            long_press(n)
            screenshot('67-my-proxies-menu')
            t = texts_now()
            r['my_menu'] = [x for x in t if x in ('Connect Proxy', 'Rename', 'Pin', 'Unpin', 'Select', 'Delete', 'Share Link', 'Copy Link')]
            if tap_label('Delete', attempts=2, exact=True) is not None:
                r['my_deleted_bulletin'], r['my_undo'] = undo_now('68a-my-proxies-deleted')
                time.sleep(2)
                r['my_back_after_undo'] = any((x['text'] or '').strip() == title for x in visible_rows())
                screenshot('68-my-proxies-undo')
    flags = [r.get(k) for k in ('old_texts_gone', 'switch_turns_on', 'switch_turns_off', 'menu_caption', 'pinned_first_on_screen',
                                'menu_has_delete', 'deleted_bulletin', 'undo_restored', 'deleted_one', 'still_out_after_update',
                                'restore_row', 'restored_back', 'my_deleted_bulletin', 'my_back_after_undo')]
    flags.append('Delete' in (r.get('my_menu') or []) and 'Select' in (r.get('my_menu') or []))
    step('round12', ok=NEW_UI[0] and all(f is True for f in flags) and r.get('timeout_index') == '0'
         and r.get('fastest_pref') == 'true' and r.get('fastest_pref_off') == 'false', **r)
    return state


def scenario_pindrop(state, lc):
    """Round 12 (R150): a pinned proxy stays in its list, on top, when the list's source no longer has it (before: it
    moved to My Proxies, and the owner found it gone). The list's link is changed to a list without it."""
    r = {}
    lst = the_list(state)
    tap_tab('Raydikalx Top 100')
    page_to_top()
    swipe_up()
    time.sleep(1)
    cur = ':'.join(current_key().split(':')[:2])
    cand = [n for n in visible_rows() if (n['text'] or '').strip() != cur]
    if len(cand) >= 2:
        target = cand[1]
        r['pinned_title'] = target['text'].strip()
        long_press(target)
        tap_label('Pin', attempts=2, exact=True)
        time.sleep(2.5)
    st = dump_state(read_prefs()[1], 'pindrop-pinned')
    pinned = [k for k, v in st.get('proxies', {}).items() if v.get('pinned')]
    r['pinned'] = len(pinned)
    page_to_top()
    if pinned and tap_label('Edit', attempts=2, exact=True) is not None:
        time.sleep(2)
        fields = [n for n in ui_nodes() if n['cls'].endswith('EditText')]
        if len(fields) >= 2:
            tap_timed(fields[1])
            time.sleep(0.8)
            shell('input keyevent KEYCODE_MOVE_END')
            shell('input keyevent ' + ' '.join(['KEYCODE_DEL'] * 140))
            time.sleep(0.8)
            type_text(PERF_BASE + 'one.txt')
            time.sleep(1)
            r['link_typed'] = any('one.txt' in (n['text'] or '') for n in ui_nodes() if n['cls'].endswith('EditText'))
            tap_label('Save', attempts=2, exact=True)
        time.sleep(15)
    st2 = dump_state(read_prefs()[1], 'pindrop-dropped')
    members, _ = list_members(st2, lst['id'])
    my, _ = list_members(st2, 'my')
    r['list_members_after'] = len(members)
    r['pinned_still_in_list'] = bool(pinned) and all(p in members for p in pinned)
    r['pinned_not_moved_to_my'] = bool(pinned) and not any(p in my for p in pinned)
    page_to_top()
    time.sleep(1)
    rows = visible_rows()
    r['pinned_row_on_top'] = bool(rows) and rows[0]['text'].strip() == r.get('pinned_title')
    screenshot('69-pinned-kept')
    step('pindrop', ok=r['pinned_still_in_list'] and r['pinned_not_moved_to_my'] and r.get('link_typed') is True, **r)
    return state


def bar_item(nodes, desc):
    """An item of the action bar (the selection's): its description, in the top 15% of the screen. Under the 145 px
    status bar, the glass bar's items end near y = 285 (54-selection.png of the round 12 runs); the tabs pinned under it
    and the rows below have other descriptions."""
    return next((n for n in nodes if (n['desc'] or '') == desc and n['b'][3] <= SCREEN[1] * 0.15), None)


def addr_of_identity(identity):
    return ':'.join(key_of_identity(identity).split(':')[:2])


def check_tag(identity):
    """ProxyCheckScheduler.tag(id): Integer.toHexString(id.hashCode()), Java's String.hashCode over UTF-16 units."""
    h = 0
    for unit in identity.encode('utf-16-be').hex(' ', 2).split():
        h = (31 * h + int(unit, 16)) & 0xFFFFFFFF
    return format(h, 'x')


def started_tags(lc, since):
    """The tags of the checks the app's scheduler started since a device time."""
    return {re.search(r'check ([0-9a-f]+) started', line).group(1) for _, line in lc.lines_since(since, SCHED_RX)}


def scenario_round13(state, lc):
    """Round 13, the owner's requests on ae2f02a: the card's Share as an icon at its corner; Update, Test All and Edit
    (no Sort button); Sort as a pill above the proxies; in a proxy's menu Check Now (its answer in a bulletin), Select
    and Save to My Proxies; a list's selection: Copy, Save, Delete with one Undo, and Check Now in "more"."""
    r = {}
    list_title = 'Raydikalx Top 100'
    lst = the_list(state)
    st = dump_state(read_prefs()[1], 'r13-start')
    members, _ = list_members(st, lst['id'])
    my_addrs = {addr_of_identity(i) for i in list_members(st, 'my')[0]}
    tap_tab(list_title)
    page_to_top()
    time.sleep(1.5)
    nodes = ui_nodes()
    screenshot('70-card')
    r['card_buttons'] = [x for x in ui_texts(nodes) if x in ('Update', 'Test All', 'Edit', 'Share', 'Sort')]
    if 'Test All' in r['card_buttons']:
        NEW_UI[0] = True  # round 13's card: round 12's screens are there too (for evidence, run after this one)
    r['no_sort_button'] = not any((n['text'] or '').strip() == 'Sort' for n in nodes)
    share = next((n for n in nodes if (n['desc'] or '') == 'Share' and not n['text']), None)
    title = next((n for n in nodes if (n['text'] or '') == list_title and n['b'][1] > SCREEN[1] * 0.2), None)
    r['share_icon'] = share['b'] if share else None
    r['title'] = title['b'] if title else None
    r['share_icon_by_title'] = bool(share and title and share['b'][0] > SCREEN[0] * 0.75 and share['b'][1] <= title['b'][3])
    # Test All: every proxy of the list checked again, now. First what runs ends (the screen's sweep), so that each
    # proxy's check after the tap is this one's.
    end = time.time() + 150
    while time.time() < end and card_checking() is not None:
        time.sleep(4)
    t0 = device_ms()
    tap_label('Test All', attempts=2, exact=True)
    # A picture at once (screencap does not wait); a screen read waits for the app to be idle, and since round 14's
    # faster checks the rows change until the last answer (run 49380178322: the first read took 5.2 s, the list was
    # done by then). Whether every proxy was checked is read from the app's own log below.
    screenshot('71-test-all')
    r['test_all_checking'] = card_checking()  # information
    # One look without it is not the end: run 52461774483 looked in between, called it done, and saw "Checking" a moment later. So: twice in a row.
    end, without = time.time() + 180, 0
    while time.time() < end and without < 2:
        without = without + 1 if card_checking() is None else 0
        time.sleep(4)
    r['test_all_done'] = without >= 2
    r['test_all_checks'] = sched_checks(lc, t0)
    r['members'] = len(members)
    tags = started_tags(lc, t0)
    r['test_all_unchecked'] = [m for m in members if check_tag(m) not in tags]
    # Sort: the pill above the proxies.
    page_to_top()
    nodes = ui_nodes()
    pill = next((n for n in nodes if (n['desc'] or '').startswith('Sort: ')), None)
    r['sort_pill'] = (pill or {}).get('desc')
    r['proxies_header'] = any((n['text'] or '') == 'Proxies' for n in nodes)
    if pill is not None:
        tap_timed(pill)
        time.sleep(1.3)
        screenshot('72-sort-menu')
        if tap_label('List order', attempts=2, exact=True) is not None:
            time.sleep(1.5)
        r['sort_pill_after'] = (next((n for n in ui_nodes() if (n['desc'] or '').startswith('Sort: ')), None) or {}).get('desc')
        screenshot('72b-sort-list-order')
        pill = next((n for n in ui_nodes() if (n['desc'] or '').startswith('Sort: ')), None)
        if pill is not None:
            tap_timed(pill)
            time.sleep(1.3)
            tap_label('By speed', attempts=2, exact=True)
            time.sleep(1.5)
    # A proxy's menu: Check Now, then Save to My Proxies (a proxy not in My Proxies yet).
    swipe_up()
    time.sleep(1)
    cur = ':'.join(current_key().split(':')[:2])
    cand = [n for n in visible_rows() if (n['text'] or '').strip() not in my_addrs | {cur}]
    my_before = tab_count(tab_node(ui_nodes(), 'My Proxies'))
    if len(cand) >= 4:
        target = cand[0]
        r['menu_target'] = target['text'].strip()
        y_before = target['b'][1]
        long_press(target)
        screenshot('73-proxy-menu')
        menu = texts_now()
        r['menu'] = [x for x in menu if x in ('Connect Proxy', 'Check Now', 'Select', 'Save to My Proxies', 'Pin', 'Rename',
                                              'Add to List…', 'Share Link', 'Copy Link', 'Delete')]
        if tap_label('Check Now', attempts=2, exact=True) is not None:
            r['check_now_bulletin'] = seen_soon(lambda x: ' answered in ' in x or x.startswith('No answer from'), 20)
            screenshot('73b-check-now')
        time.sleep(4)
        n = next((x for x in visible_rows() if (x['text'] or '').strip() == r['menu_target']), None)
        # Round 13: the row the owner checked stays where it was (run 49287242379: it jumped to its new place).
        r['check_now_row_y'] = [y_before, n['b'][1] if n else None]
        r['check_now_row_kept'] = n is not None and abs(n['b'][1] - y_before) < 15
        if n is not None:
            long_press(n)
            if tap_label('Save to My Proxies', attempts=2, exact=True) is not None:
                r['saved_box'] = bulletin_box('73c-saved')
                r['saved_bulletin'] = seen_soon(lambda x: x == 'Saved to My Proxies', 4) is not None or r['saved_box']
                time.sleep(2)
            n = next((x for x in visible_rows() if (x['text'] or '').strip() == r['menu_target']), None)
            if n is not None:  # saved: its menu has no Save any more
                long_press(n)
                r['menu_after_save'] = [x for x in texts_now() if x in ('Save to My Proxies', 'Check Now')]
                shell('input keyevent KEYCODE_BACK')
                time.sleep(1)
        r['my_count'] = [my_before, tab_count(tab_node(ui_nodes(), 'My Proxies'))]
        r['saved_to_my'] = my_before is not None and r['my_count'][1] == my_before + 1
        # A selection in the list: Select from the menu, two more with a tap; Copy.
        rows = [x for x in visible_rows() if (x['text'] or '').strip() != cur]
        if len(rows) >= 3:
            long_press(rows[0])
            tap_label('Select', attempts=2, exact=True)
            time.sleep(1)
            tap_timed(rows[1])
            time.sleep(0.6)
            tap_timed(rows[2])
            time.sleep(1)
            screenshot('74-selection')
            nodes = ui_nodes()
            r['selection_bar'] = [d for d in ('Save to My Proxies', 'Copy Link', 'Share', 'Delete', 'More options') if bar_item(nodes, d)]
            r['selection_count'] = next((x for x in ui_texts(nodes) if x == '3'), None)
            # Every row's name moves aside for its checkbox (21dp -> 53dp from the left), also the rows RecyclerView
            # kept just above the screen, which come back without a bind: a little scroll down brings them.
            w, h = SCREEN
            r['selection_name_x'] = sorted({n['b'][0] for n in visible_rows(nodes)})
            shell(f'input swipe {w // 2} {int(h * 0.45)} {w // 2} {int(h * 0.6)} 400')
            time.sleep(1.5)
            screenshot('74b-selection-scrolled')
            r['selection_name_x_scrolled'] = sorted({n['b'][0] for n in visible_rows()})
            item = bar_item(ui_nodes(), 'Copy Link')
            if item is not None:
                tap_timed(item)
                time.sleep(0.4)
                screenshot('74c-copied')  # the bulletin stays 1.5 s: a picture first, then the screen read
                r['copied_bulletin'] = seen_soon(lambda x: x == '3 links copied', 4)
            time.sleep(2)
            r['name_x_after'] = sorted({n['b'][0] for n in visible_rows()})
            # Delete two, with one Undo.
            st0 = dump_state(read_prefs()[1], 'r13-before-delete')
            before, _ = list_members(st0, lst['id'])
            rows = [x for x in visible_rows() if (x['text'] or '').strip() != cur]
            long_press(rows[1])
            tap_label('Select', attempts=2, exact=True)
            time.sleep(1)
            tap_timed(rows[2])
            time.sleep(1)
            item = bar_item(ui_nodes(), 'Delete')
            if item is not None:
                tap_timed(item)
                r['deleted_bulletin'], r['undo_tapped'] = undo_now('75-deleted-two', '2 proxies deleted')
                time.sleep(2.5)
            after, _ = list_members(dump_state(read_prefs()[1], 'r13-after-undo'), lst['id'])
            r['undo_restored_both'] = len(after) == len(before) and set(after) == set(before)
            # "More": Check Now for a selection.
            rows = [x for x in visible_rows() if (x['text'] or '').strip() != cur]
            long_press(rows[0])
            tap_label('Select', attempts=2, exact=True)
            time.sleep(1)
            item = bar_item(ui_nodes(), 'More options')
            if item is not None:
                tap_timed(item)
                time.sleep(1.2)
                screenshot('76-selection-more')
                r['more_menu'] = [x for x in texts_now() if x in ('Check Now', 'Add to List…')]
                t1 = device_ms()
                tap_label('Check Now', attempts=2, exact=True)
                time.sleep(3)
                r['more_check_started'] = sched_checks(lc, t1)
                r['selection_ended'] = bar_item(ui_nodes(), 'More options') is None
    # What Copy put on the clipboard: pasted into My Proxies' Add Proxy > Paste Links, read, then Cancel.
    tap_tab('My Proxies')
    page_to_top()
    for _ in range(3):
        if find(ui_nodes(), 'Add Proxy', exact=True) is not None:
            break
        swipe_up()
    if tap_label('Add Proxy', attempts=2, exact=True) is not None and tap_label('Paste Links', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        field = next((n for n in ui_nodes() if n['cls'].endswith('EditText')), None)
        if field is not None:
            # The paste key into the focused field: the system's "Paste" bubble is a window of its own that the
            # screen dump leaves out (run 49295714648, 78-clipboard-pasted.png: it was there, the dump had no node).
            tap_timed(field)
            time.sleep(0.6)
            shell('input keyevent KEYCODE_PASTE')
            time.sleep(1.2)
            field = next((n for n in ui_nodes() if n['cls'].endswith('EditText')), None)
            text = (field or {}).get('text') or ''
            r['clipboard_links'] = len(re.findall(r'https://t\.me/(?:proxy|socks|webproxy)\?', text))  # ProxySettings.getLink
            screenshot('78-clipboard-pasted')
        tap_label('Cancel', attempts=2, exact=True)
        time.sleep(1.2)
    # My Proxies: its selection has no Save (they are in My Proxies already).
    tap_tab('My Proxies')
    page_to_top()
    my_row = first_my_proxy_row(ui_nodes())
    if my_row is not None:
        long_press(my_row)
        if tap_label('Select', attempts=2, exact=True) is not None:
            time.sleep(1)
            nodes = ui_nodes()
            screenshot('77-my-selection')
            r['my_selection_bar'] = [d for d in ('Save to My Proxies', 'Copy Link', 'Share', 'Delete', 'More options') if bar_item(nodes, d)]
            shell('input keyevent KEYCODE_BACK')
            time.sleep(1)
            r['my_selection_back'] = bar_item(ui_nodes(), 'Copy Link') is None
    flags = [r.get('no_sort_button'), r.get('share_icon_by_title'),
             r.get('test_all_done'), len(members) > 0 and r.get('test_all_unchecked') == [], r.get('proxies_header'),
             r.get('sort_pill') == 'Sort: By speed', r.get('sort_pill_after') == 'Sort: List order',
             r.get('check_now_bulletin') is not None, r.get('check_now_row_kept'), r.get('saved_bulletin'), r.get('saved_to_my'),
             r.get('menu_after_save') == ['Check Now'], r.get('clipboard_links') == 3,
             r.get('deleted_bulletin'), r.get('undo_tapped'), r.get('undo_restored_both'),
             (r.get('more_check_started') or 0) > 0, r.get('selection_ended'), r.get('my_selection_back')]
    # A row's name starts 21dp into the page's inset card (x = 33): 91 px; moved aside, 32dp more: 179 px (440 dpi).
    shifted = lambda xs: bool(xs) and all(x >= 135 for x in xs)
    flags += [shifted(r.get('selection_name_x')), shifted(r.get('selection_name_x_scrolled')),
              bool(r.get('name_x_after')) and all(x < 135 for x in r['name_x_after'])]
    flags.append(sorted(r.get('card_buttons') or []) == ['Edit', 'Share', 'Test All', 'Update'])
    flags.append(set(r.get('menu') or []) >= {'Check Now', 'Select', 'Save to My Proxies', 'Delete'})
    flags.append(r.get('selection_bar') == ['Save to My Proxies', 'Copy Link', 'Share', 'Delete', 'More options'])
    flags.append(r.get('more_menu') == ['Check Now', 'Add to List…'])
    flags.append(r.get('my_selection_bar') == ['Copy Link', 'Share', 'Delete', 'More options'])
    r['flags'] = flags
    step('round13', ok=all(f is True for f in flags), **r)
    return state


def set_rotation_timeout_index(index):
    """Auto-switch's timeout (0 = 5 s) in userconfing.xml, with the app stopped (it keeps its prefs in memory)."""
    shell(f'am force-stop {PKG}')
    time.sleep(1)
    f = 'shared_prefs/userconfing.xml'
    xml = shell(f'run-as {PKG} cat {f}')
    if 'name="proxyRotationTimeout"' in xml:
        xml = re.sub(r'<int name="proxyRotationTimeout" value="\d+" />', f'<int name="proxyRotationTimeout" value="{index}" />', xml)
    else:
        xml = xml.replace('</map>', f'    <int name="proxyRotationTimeout" value="{index}" />\n</map>')
    with open(os.path.join(OUT, 'userconfing.xml'), 'w', encoding='utf-8') as fh:
        fh.write(xml)
    # Written by the app's own user (run-as), from adb's stdin: a file under /data/local/tmp may not be readable to it.
    subprocess.run(['adb', 'exec-in', f"run-as {PKG} sh -c 'cat > {f}'"], input=xml.encode('utf-8'), capture_output=True, timeout=60)
    back = None
    for _ in range(4):  # run 50854938123 read an empty file right after the write (the app then used the new value)
        back = pref(shell(f'run-as {PKG} cat {f}'), 'int', 'proxyRotationTimeout')
        if back is not None:
            break
        time.sleep(0.5)
    return back


def scenario_menustress(state, lc):
    """Run 49287242379 froze (ANR) on a long press on the row just pinned, after night-mode switches (round12), and
    after a selection in the list's tab that a tab change ended. Those steps 12 times, night and day in turn;
    Telegram's ANR traces are saved if it stops responding."""
    r = {'rounds': []}
    list_title = 'Raydikalx Top 100'
    for i in range(12):
        shell('cmd uimode night ' + ('yes' if i % 2 == 0 else 'no'))
        time.sleep(4)
        tap_tab(list_title)
        page_to_top()
        swipe_up()
        time.sleep(1)
        titles, rows = row_titles()
        if len(rows) < 5:
            r['rounds'].append({'i': i, 'rows': len(rows)})
            continue
        done = {'i': i}
        # A selection, ended by going to another tab and back (round 13).
        long_press(rows[0])
        if tap_label('Select', attempts=2, exact=True) is not None:
            time.sleep(0.8)
            tap_timed(rows[1])
            time.sleep(0.5)
            tap_timed(rows[2])
            time.sleep(0.5)
            tap_tab('My Proxies')
            done['selection_ended_by_tab'] = bar_item(ui_nodes(), 'Copy Link') is None
            tap_tab(list_title)
            page_to_top()
            swipe_up()
            time.sleep(1)
            titles, rows = row_titles()
        if len(rows) < 5:
            r['rounds'].append(done)
            continue
        title = rows[3]['text'].strip()
        long_press(rows[3])
        done['pin_tapped'] = tap_label('Pin', 'Unpin', attempts=2, exact=True) is not None
        time.sleep(2.5)
        n = next((x for x in visible_rows() if (x['text'] or '').strip() == title), None)
        if n is not None:
            long_press(n)
            time.sleep(1)
            done['menu_again'] = [x for x in texts_now() if x in ('Pin', 'Unpin', 'Check Now')]
            tap_label('Unpin', 'Pin', attempts=2, exact=True)
            time.sleep(2)
        done['title'] = title
        r['rounds'].append(done)
    shell('cmd uimode night no')
    time.sleep(3)
    r['menus_opened'] = sum(1 for x in r['rounds'] if x.get('menu_again'))
    step('menustress', ok=not APP_ANRS and r['menus_opened'] == 12, **r)
    return state


def proxy_button_present(nodes=None):
    """The login screen's proxy button (as open_proxy_screen finds it)."""
    nodes = ui_nodes() if nodes is None else nodes
    w, h = SCREEN
    return any(n['clickable'] and n['cls'].endswith('ImageView') and center(n)[0] > w * 0.75 and center(n)[1] < h * 0.15
               for n in nodes)


def scenario_loginbutton(state, lc):
    """Run 49350287590: after round12 (night mode on and off), Back from the proxy screen showed Telegram's login
    screen without its proxy button, with the proxy on, and evidence could not open the proxy screen again. Here:
    Back with nothing switched, then night mode on and off on the proxy screen and Back again (information)."""
    r = {}
    shell('input keyevent KEYCODE_BACK')
    time.sleep(2.5)
    r['button_after_back'] = proxy_button_present()
    screenshot('80-login-after-back')
    if open_proxy_screen() is not None:
        time.sleep(2.5)
        shell('cmd uimode night yes')
        time.sleep(5)
        shell('cmd uimode night no')
        time.sleep(5)
        shell('input keyevent KEYCODE_BACK')
        time.sleep(2.5)
        r['button_after_night_switch'] = proxy_button_present()
        screenshot('81-login-after-night-switch')
        r['proxy_enabled'] = pref(read_prefs()[1], 'boolean', 'proxy_enabled')
        if r['button_after_night_switch']:
            open_proxy_screen()
            time.sleep(2)
    step('loginbutton', **r)
    return state


class DelayRelay:
    """A TCP relay on the runner in front of a real proxy, holding every chunk for `delay` seconds in each direction
    (order kept, no bandwidth limit): a proxy that works, on a slow path. The emulator reaches the runner as 10.0.2.2.
    Round 14: the owner's "Unavailable, but it connects and is fast; Check Now says no answer"."""

    def __init__(self, host, port, listen_port=7071):
        self.delay = 0.0
        self.target = (host, int(port))
        self.port = listen_port
        self.connections = 0
        self.loop = asyncio.new_event_loop()
        threading.Thread(target=self.loop.run_forever, daemon=True).start()
        asyncio.run_coroutine_threadsafe(self._start(), self.loop).result(15)

    async def _start(self):
        self.server = await asyncio.start_server(self._handle, '0.0.0.0', self.port)

    async def _pipe(self, reader, writer):
        queue = asyncio.Queue()

        async def read():
            try:
                while True:
                    data = await reader.read(65536)
                    await queue.put((time.monotonic() + self.delay, data))
                    if not data:
                        break
            except Exception:
                await queue.put((time.monotonic(), b''))

        async def write():
            try:
                while True:
                    due, data = await queue.get()
                    wait = due - time.monotonic()
                    if wait > 0:
                        await asyncio.sleep(wait)
                    if not data:
                        break
                    writer.write(data)
                    await writer.drain()
            except Exception:
                pass
            finally:
                try:
                    writer.close()
                except Exception:
                    pass

        await asyncio.gather(read(), write())

    async def _handle(self, reader, writer):
        self.connections += 1
        try:
            up_reader, up_writer = await asyncio.wait_for(asyncio.open_connection(*self.target), 10)
        except Exception:
            writer.close()
            return
        await asyncio.gather(self._pipe(reader, up_writer), self._pipe(up_reader, writer))


ENGINE_SENT_RX = re.compile(r'MTProtoEngine#(\d+) dc\d+\] msg #(\d+) ')
ENGINE_RESULT_RX = re.compile(r'MTProtoEngine#(\d+) dc\d+\] #(\d+) msg_id=\S+ -> result')


def check_sessions(lc, since=0):
    """The engine sessions of proxy checks ("engine proxy check N on session H")."""
    return {m.group(1) for _, line in lc.lines_since(since, r'engine proxy check -?\d+ on session')
            for m in [re.search(r'on session (\d+)', line)] if m}


def main_request_seconds(lc, since, timeout):
    """Seconds from the first request a session other than a proxy check sends after `since` to its answer, from the
    engine's own log; None if none is answered within timeout."""
    end = time.time() + timeout
    while time.time() < end:
        exclude = check_sessions(lc)
        sent = {}
        for t, line in lc.lines_since(since, r'mtproto-engine: \[MTProtoEngine#'):
            m = ENGINE_SENT_RX.search(line)
            if m and m.group(1) not in exclude:
                sent.setdefault((m.group(1), m.group(2)), t)
                continue
            m = ENGINE_RESULT_RX.search(line)
            if m and (m.group(1), m.group(2)) in sent:
                return round((t - sent[(m.group(1), m.group(2))]) / 1000, 2)
        time.sleep(1)
    return None


def current_state(lc):
    hits = lc.lines_since(0, STATE_RX)
    return re.search(STATE_RX, hits[-1][1]).group(2) if hits else None


def scenario_slowpath(state, lc):
    """Round 14 (the owner, after round 13: a proxy shown Unavailable connects and is fast, but even its own Check Now
    gets no answer). A working list proxy behind DelayRelay: connected through it, then Check Now on it with 0 to
    1.5 s added each way, the connection's state and the checks' own log lines alongside; then a fresh connection at
    the slowest."""
    r = {'delays': []}
    good = best_working(state)
    if not good:
        step('slowpath', ok=False, error='no working proxy')
        return state
    _, server, port, _, _, secret = good[0][2].split('|')
    relay = DelayRelay(server, port)
    r['target'] = f'{server}:{port}'
    title = f'10.0.2.2:{relay.port}'
    link = f'tg://proxy?server=10.0.2.2&port={relay.port}&secret={secret}'
    t = connect_link(link, '82-slowpath-connect')
    c = wait_connected(lc, t, 45) if t else None
    r['connected_ms'] = (c - t) if c and t else None
    time.sleep(3)
    for d in (0.0, 0.3, 0.6, 0.9, 1.2, 1.5):
        relay.delay = d
        time.sleep(4)
        entry = {'one_way_s': d, 'state_before': current_state(lc), 'relay_connections_before': relay.connections}
        tap_tab('My Proxies')
        page_to_top()
        row = None
        for _ in range(3):
            row = next((n for n in ui_nodes() if (n['text'] or '').strip() == title), None)
            if row is not None:
                break
            swipe_up()
        if row is None:
            entry['row'] = None
            r['delays'].append(entry)
            continue
        t0 = device_ms()
        long_press(row)
        if tap_label('Check Now', attempts=2, exact=True) is None:
            entry['menu'] = texts_now()[:12]
            shell('input keyevent KEYCODE_BACK')
            r['delays'].append(entry)
            continue
        nodes = ui_nodes()
        n = next((x for x in nodes if (x['text'] or '').strip() == title), None)
        entry['row_right_after'] = row_status(nodes, n) if n else None  # the proxy in use: Connected, no old ping
        entry['bulletin'] = seen_soon(lambda x: ' answered in ' in x or x.startswith('No answer from'), 45)
        time.sleep(1)
        entry['seconds'] = round((device_ms() - t0) / 1000, 1)
        entry['scheduler'] = [line.split('proxy lists: ', 1)[-1][:90] for _, line in lc.lines_since(t0, r'proxy lists: check')]
        entry['engine'] = [line.split('engine proxy check', 1)[-1][:60] for _, line in lc.lines_since(t0, r'engine proxy check')]
        entry['engine_log'] = [line.split('mtproto-engine: ', 1)[-1][:110] for _, line in lc.lines_since(t0, r'mtproto-engine: ')][:30]
        entry['state_after'] = current_state(lc)
        entry['state_changes'] = [m.group(0) for _, line in lc.lines_since(t0, STATE_RX) for m in [re.search(STATE_RX, line)] if m]
        entry['relay_connections_opened'] = relay.connections - entry['relay_connections_before']
        screenshot('83-slowpath-%d' % int(d * 1000))
        # The connection itself on this path: to another proxy and back, then the first request the main session
        # sends through the relay, and how long its answer takes (a working proxy answers in about one round trip).
        other = link_of(good[1][2]) if len(good) > 1 else None
        if other:
            t2 = connect_link(other, '84a-slowpath-other')
            if t2:
                wait_connected(lc, t2, 45)
            time.sleep(2)
            t3 = connect_link(link, '84-slowpath-back')
            entry['main_request_s'] = main_request_seconds(lc, t3, 45) if t3 else None
        r['delays'].append(entry)
    relay.delay = 0.0
    step('slowpath', **r)
    return state


def row_status(nodes, title):
    """A proxy row's status ("Checking...", "Available", ...) and its ping chip ("274 ms" or None), from the nodes
    under its title within the row (64dp)."""
    x1, y1, x2, y2 = title['b']
    band = [n for n in nodes if n['b'][1] >= y1 - 10 and n['b'][3] <= y2 + 120 and n is not title]
    status = next((n['text'].split(' \u00b7 ')[-1] for n in band
                   if n['b'][1] >= y2 - 5 and (n['text'] or '').split(' \u00b7 ')[-1] in STATUS_TEXTS), None)
    ping = next((n['text'].strip() for n in band if PING_RX.match((n['text'] or '').strip())), None)
    return status, ping


def wait_row_status(title, want, seconds):
    """Polls until the row titled `title` shows a status in `want`; returns (status, ping) seen last."""
    end = time.time() + seconds
    last = None
    while time.time() < end:
        nodes = ui_nodes()
        n = next((x for x in nodes if (x['text'] or '').strip() == title), None)
        last = row_status(nodes, n) if n else None
        if last and last[0] in want:
            return last
        time.sleep(1)
    return last


def scenario_round14(state, lc):
    """Round 14, the owner: "Test All or Check Now, and the proxy keeps its old ping; it never says Checking, then the
    new ping". On the emulator a check answers in under a second since round 14 (the bound key), faster than a screen
    read, so the proxy checked here is a slow one: behind DelayRelay with 1 s added each way, in a list of one's own
    ("Slow"), not the proxy in use. Right after Test All, and after Check Now, its row says "Checking..."; then
    "Available" with the new ping. The rows of the big list right after its Test All are kept as information."""
    r = {}
    good = best_working(state)
    if not good:
        step('round14', ok=False, error='no working proxy')
        return state
    _, server, port, _, _, secret = good[0][2].split('|')
    relay = DelayRelay(server, port, listen_port=7072)
    relay.delay = 1.0
    title = f'10.0.2.2:{relay.port}'
    link = f'tg://proxy?server=10.0.2.2&port={relay.port}&secret={secret}'
    # The big list's rows right after its Test All (information: its checks may answer before the screen is read).
    tap_tab('Raydikalx Top 100')
    page_to_top()
    end = time.time() + 150
    while time.time() < end and card_checking() is not None:
        time.sleep(4)
    if tap_label('Test All', attempts=2, exact=True) is not None:
        nodes = ui_nodes()
        r['big_list_rows'] = [((n['text'] or '').strip(),) + row_status(nodes, n) for n in visible_rows(nodes)]
    # A list of one's own, Slow, with the slow proxy in it.
    if tap_tab('New List') is not None and tap_label('Create a List', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        shell('input text Slow')
        time.sleep(1)
        tap_label('Create', attempts=2, exact=True)
        time.sleep(3)
    tap_tab('Slow')
    page_to_top()
    if tap_label('Add Proxy', attempts=2, exact=True) is not None and tap_label('Paste Links', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        type_text(link)
        time.sleep(1)
        tap_label('Add', attempts=2, exact=True)
        time.sleep(2)
    r['added_first_check'] = wait_row_status(title, ('Available', 'Unavailable'), 40)
    screenshot('85a-slow-list')
    # Test All in Slow: the row says Checking right after the tap.
    page_to_top()
    if tap_label('Test All', attempts=2, exact=True) is not None:
        nodes = ui_nodes()
        screenshot('85-test-all-slow-row')
        n = next((x for x in nodes if (x['text'] or '').strip() == title), None)
        r['test_all_right_after'] = row_status(nodes, n) if n else None
        r['test_all_after'] = wait_row_status(title, ('Available', 'Unavailable'), 40)
    # Check Now on it: Checking right after, then the new ping.
    nodes = ui_nodes()
    n = next((x for x in nodes if (x['text'] or '').strip() == title), None)
    if n is not None:
        long_press(n)
        if tap_label('Check Now', attempts=2, exact=True) is not None:
            nodes = ui_nodes()
            screenshot('86-check-now-slow-row')
            n2 = next((x for x in nodes if (x['text'] or '').strip() == title), None)
            r['check_now_right_after'] = row_status(nodes, n2) if n2 else None
            r['check_now_after'] = wait_row_status(title, ('Available', 'Unavailable'), 40)
            screenshot('86b-check-now-answered')
    relay.delay = 0.0
    answered = lambda x: bool(x) and x[0] == 'Available' and x[1] is not None
    flags = [(r.get('test_all_right_after') or (None,))[0] == 'Checking...', answered(r.get('test_all_after')),
             (r.get('check_now_right_after') or (None,))[0] == 'Checking...', answered(r.get('check_now_after'))]
    r['flags'] = flags
    step('round14', ok=all(flags), **r)
    return state


UA_NAMES = [
    'x' * 64,  # the owner's screenshot (round 15): a long name ran out of the tab strip's box
    'Raydikalx Premium Proxies for Iran, fast and tested every 15 min',
    '\u067e\u0631\u0648\u06a9\u0633\u06cc\u200c\u0647\u0627\u06cc \u067e\u0631\u0633\u0631\u0639\u062a \u0627\u06cc\u0631\u0627\u0646 \u0628\u0631\u0627\u06cc \u0647\u0645\u0631\u0627\u0647 \u0627\u0648\u0644 \u0648 \u0627\u06cc\u0631\u0627\u0646\u0633\u0644',
    '\U0001F680\U0001F525 Fast Proxies \U0001F1EE\U0001F1F7\u2728',
]
UA_FILES = ['one.txt', 'perf-1.txt', 'perf-2.txt', 'perf-3.txt']
# 64 characters, as long as a name may be (Limits.MAX_NAME_CODE_POINTS): the Check Now bulletin's worst case.
UA_PROXY_NAME = 'Amsterdam Premium #1 (fast, tested every day, do not share this)'
UA_PROXY_NAME_FA = '\u067e\u0631\u0648\u06a9\u0633\u06cc \u0622\u0645\u0633\u062a\u0631\u062f\u0627\u0645'


def named_list_link(file, name):
    return ('tg://proxy?list=' + urllib.parse.quote(PERF_BASE + file, safe='') + '&name='
            + urllib.parse.quote(name, safe=''))


def tap_tab_scrolling(label, tries=6):
    """A tab that may be off the strip: the strip is moved a little at a time, toward its start first, then toward its
    end, until the tab shows, then tapped (run 49401630211: one fast swipe jumped over the tabs in between)."""
    for i in range(tries * 2):
        nodes = ui_nodes()
        n = tab_node(nodes, label)
        if n is not None:
            tap_timed(n)
            time.sleep(1.8)
            return n
        tabs = [x for x in nodes if x['desc'] and not x['text'] and x['b'][3] - x['b'][1] < 260
                and x['b'][1] < SCREEN[1] * 0.4 and re.search(r'\d$', x['desc'].strip())]
        y = center(tabs[0])[1] if tabs else int(SCREEN[1] * 0.16)
        w = SCREEN[0]
        to_start = i < tries
        if to_start != RTL[0]:
            shell(f'input swipe {int(w * 0.35)} {y} {int(w * 0.65)} {y} 400')
        else:
            shell(f'input swipe {int(w * 0.65)} {y} {int(w * 0.35)} {y} 400')
        time.sleep(1)
    return None


def back_to_proxy_screen():
    """After a change of font size or screen size the app starts again on its intro (before login, Telegram does not
    keep its screens): Start Messaging, then the proxy screen from the login screen's button."""
    time.sleep(3)
    if find(ui_nodes(), 'Start Messaging', exact=True) is not None:
        tap_label('Start Messaging', attempts=2, exact=True)
        time.sleep(4)
    if find(ui_nodes(), 'Proxy Settings', exact=True) is None:
        open_proxy_screen()
        time.sleep(3)


def wait_log(lc, pattern, since, seconds):
    """(device ms, line) of the first log line at or after since that matches pattern, read as the log grows (not the
    whole file again each time: a bulletin is gone 1.5 s after its line); None after seconds."""
    rx = re.compile(pattern)
    deadline = time.time() + seconds
    pos = 0
    with open(lc.path, 'rb') as f:
        while True:
            f.seek(pos)
            chunk = f.read()
            end = chunk.rfind(b'\n') + 1
            for raw in chunk[:end].split(b'\n'):
                line = raw.decode('utf-8', 'replace').rstrip('\r')
                m = re.match(r'\s*(\d+)\.(\d{3})\s', line)
                if m and int(m.group(1)) * 1000 + int(m.group(2)) >= since and rx.search(line):
                    return int(m.group(1)) * 1000 + int(m.group(2)), line
            pos += end
            if time.time() > deadline:
                return None
            time.sleep(0.1)


def check_answer_shots(lc, identity, since, prefix, seconds=25):
    """After a Check Now: waits for the scheduler's final answer of that proxy's check in the log (ok, or failed for
    good; a first failure is tried again), then pictures right away and twice more, while the bulletin shows (1.5 s
    for no answer, 2.75 s for an answer). Returns (device ms, line) of the answer, or None."""
    hit = wait_log(lc, r'proxy lists: check %s (ok, \d+ ms|failed( again)?\s*$)' % check_tag(identity), since, seconds)
    if hit is None:
        log(prefix + ': no answer in the log within %d s' % seconds)
        screenshot(prefix + '-none')
        return None
    log(prefix + ': answered %.2f s after the tap: %s' % ((hit[0] - since) / 1000, hit[1].split('proxy lists: ')[-1]))
    for i in range(3):
        screenshot('%s-%d' % (prefix, i))
        time.sleep(0.35)
    return hit


def identity_of_addr(addr):
    """The identity of the proxy at host:port, from the app's saved state (any list)."""
    st = dump_state(read_prefs()[1], 'identity-of-' + addr.replace(':', '-'))
    for l in st.get('lists', []):
        for m in l.get('members', []):
            if addr_of_identity(m['id']) == addr:
                return m['id']
    return None


def row_addr(nodes, title):
    """host:port from a proxy row's second line ("host:port \u00b7 status"), under its title."""
    y2 = title['b'][3]
    for n in nodes:
        if n is not title and n['b'][1] >= y2 - 5 and n['b'][3] <= y2 + 120:
            first = (n['text'] or '').split(' \u00b7 ')[0].strip()
            if re.match(r'^[^\s:]+:\d+$', first):
                return first
    return None


def reveal_row(text, tries=6):
    """A row's title node where nothing covers it: below the tab strip (it sticks to the top once the page scrolls,
    and rows pass under it: run 49447957839, a long press there opened no menu) and above the navigation bar. The page
    is dragged slowly (no fling) by as much as the row is off; a row the dump leaves out (not visible yet) by a third
    of the screen."""
    w, h = SCREEN
    x = w // 2
    for i in range(tries):
        nodes = ui_nodes()
        # Not a copy with no size: a page next to the shown one is kept in the tree (run 49451960881: (0, 0, 0, 0)).
        n = next((x_ for x_ in nodes if (x_['text'] or '').strip() == text
                  and x_['b'][2] > x_['b'][0] and x_['b'][3] > x_['b'][1]), None)
        tabs = tab_node(nodes, 'My Proxies')
        top = tabs['b'][3] if tabs is not None else 0
        log('reveal_row %d: row %s, tab strip bottom %d, screen %dx%d' % (i, n['b'] if n else None, top, w, h))
        if n is not None and n['b'][1] > top + 30 and center(n)[1] < h * 0.85:  # the strip's glass: ~20 px more
            return n
        if n is None:
            d = int(h * 0.33)  # not laid out or not visible yet: up a third
            shell(f'input swipe {x} {int(h * 0.75)} {x} {int(h * 0.75) - d} 900')
        elif n['b'][1] <= top + 30:  # under the tab strip: the page down until the row is a little below it
            d = min(int(h * 0.4), top + 120 - n['b'][1] + 20)
            shell(f'input swipe {x} {int(h * 0.45)} {x} {int(h * 0.45) + d} 900')
        else:  # too low: up until its centre is at 60%
            d = min(int(h * 0.4), center(n)[1] - int(h * 0.6) + 20)
            shell(f'input swipe {x} {int(h * 0.8)} {x} {int(h * 0.8) - d} 900')
        time.sleep(1.2)
    return None


def ua_check_now(lc, r, nodes, row, prefix, identity=None):
    """Check Now from a named row's menu, and its bulletin when the check answers (r[prefix]: seconds after the tap,
    and the answer)."""
    if identity is None:
        addr = row_addr(nodes, row)
        identity = identity_of_addr(addr) if addr else None
        r.setdefault('named_identity', identity)
    long_press(row)
    t_tap = device_ms()
    if tap_label('Check Now', attempts=2, exact=True) is None:
        r[prefix] = 'no Check Now in the menu'
        return
    t_after = device_ms()  # the tap was sent; reading the menu before it takes a dump's time (it waits for idle)
    if identity is None:
        r[prefix] = 'proxy not found in the state'
        shots_burst(prefix)
        return
    hit = check_answer_shots(lc, identity, t_tap, prefix)
    if hit is None:
        r[prefix] = None
    else:
        started = wait_log(lc, r'proxy lists: check %s started' % check_tag(identity), t_tap, 1)
        r[prefix] = {'answer': hit[1].split('proxy lists: ')[-1],
                     'tap_to_start_s': round((started[0] - t_after) / 1000, 2) if started else None,
                     'start_to_answer_s': round((hit[0] - started[0]) / 1000, 2) if started else None,
                     'started': started[1].split('proxy lists: ')[-1] if started else None}
    time.sleep(2.5)


def shots_burst(prefix, count=6, every=0.45):
    """Pictures in quick succession (screencap does not wait for the app), for a bulletin that shows 1.5 s."""
    for i in range(count):
        screenshot('%s-%d' % (prefix, i))
        time.sleep(every)


def ua_shots(prefix):
    """The screen's top (Use Proxy, Auto-switch, tabs), a list's card and rows, and its rows further down."""
    page_to_top()
    time.sleep(1)
    screenshot(prefix + '-top')
    swipe_up()
    screenshot(prefix + '-rows')


def scenario_cardage(state, lc):
    """Round 15: a list's card says how long ago the list was updated ("updated 5 min ago"); does the text move on
    while the screen stays open, untouched? Read from the screen twice, 150 s apart, against the age the app's saved
    state gives (lastUpdatedAt)."""
    r = {}
    lst = the_list(state)
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    time.sleep(2)

    def shown():
        n = next((x for x in ui_nodes() if re.search(r'updated|just now', x['text'] or '')), None)
        return n['text'] if n else None

    st = dump_state(read_prefs()[1], 'cardage')
    l = next((x for x in st.get('lists', []) if lst and x.get('id') == lst['id']), None)
    updated_at = l.get('lastUpdatedAt') if l else None
    r['t0_age_s'] = None
    t0 = device_ms()
    r['shown0'] = shown()
    screenshot('ca-0-card')
    time.sleep(150)
    t1 = device_ms()
    r['shown1'] = shown()
    screenshot('ca-1-card-150s-later')
    if updated_at:
        r['t0_age_s'] = round((t0 - updated_at) / 1000)
        r['t1_age_s'] = round((t1 - updated_at) / 1000)
    r['moved_on'] = r['shown0'] != r['shown1']
    step('cardage', **r)
    return state


def scenario_uiaudit(state, lc):
    """Round 15, the owner: "check the whole UI for problems; e.g. a long list name runs out of the tab strip's box".
    Screens with hard cases, as pictures: lists named long (64 x), with spaces, in Persian, with emoji; a proxy named
    long, pinned, checked; the sort pill's other value; a selection of ten; night mode; large text (1.3); a small
    screen (360 x 640 dp); the add sheet of a list with a long name. Information: no check passes or fails here."""
    r = {'lists_added': []}
    for file, name in zip(UA_FILES, UA_NAMES):
        r['lists_added'].append(add_via_sheet(named_list_link(file, name), 'ua-add'))
    time.sleep(3)
    tap_tab('My Proxies')
    page_to_top()
    time.sleep(2)
    screenshot('ua-01-tabs-start')
    for i, name in enumerate(UA_NAMES):
        if tap_tab_scrolling(name[:20]) is not None:
            page_to_top()
            time.sleep(1.5)
            screenshot('ua-02-card-%d' % i)
            if i == 0:
                long_press_tab(name[:20])
                time.sleep(1.2)
                screenshot('ua-03-tab-menu')
                shell('input keyevent KEYCODE_BACK')
                time.sleep(1)
                if tap_label('Edit', attempts=2, exact=True) is not None:
                    time.sleep(2)
                    screenshot('ua-04-edit-list')
                    shell('input keyevent KEYCODE_BACK')
                    time.sleep(1.5)
                    if find(ui_nodes(), 'Discard', exact=True) is not None:
                        tap_label('Discard', attempts=1, exact=True)
                        time.sleep(1)
    screenshot('ua-01b-tabs-end')
    # A proxy named long, pinned (the pin after its name), and checked (the bulletin names it).
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    swipe_up()
    time.sleep(1)
    cur = ':'.join(current_key().split(':')[:2])
    rows = [n for n in visible_rows() if (n['text'] or '').strip() != cur]
    if len(rows) >= 2:
        long_press(rows[1])
        if tap_label('Rename', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            type_text(UA_PROXY_NAME)
            time.sleep(1)
            screenshot('ua-05-rename-dialog')
            tap_label('Save', 'Done', attempts=2, exact=True)
            time.sleep(2)
        n = next((x for x in ui_nodes() if (x['text'] or '').strip() == UA_PROXY_NAME), None)
        if n is not None:
            screenshot('ua-06-long-name-row')
            long_press(n)
            screenshot('ua-07-menu-long-name')
            if tap_label('Pin', attempts=2, exact=True) is not None:
                time.sleep(2.5)
                screenshot('ua-08-long-name-pinned')
            nodes = ui_nodes()
            n = next((x for x in nodes if (x['text'] or '').strip() == UA_PROXY_NAME), None)
            if n is not None:
                ua_check_now(lc, r, nodes, n, 'ua-09-bulletin-long-name')
    # A proxy named in Persian (a link's name: adb cannot type Persian), in My Proxies: its row, and the Check Now
    # bulletin that names it in an English sentence.
    # Another proxy than the one named long: run 49447957839 linked that same one, and its row kept the long name.
    good = best_working(state, exclude={r.get('named_identity')})
    if good:
        connect_link(link_of(good[0][2]) + '&name=' + urllib.parse.quote(UA_PROXY_NAME_FA, safe=''), 'ua-09a-persian-link')
        time.sleep(3)
        tap_tab_scrolling('My Proxies')
        page_to_top()
        n = next((x for x in ui_nodes() if (x['text'] or '').strip() == UA_PROXY_NAME_FA), None)
        r['persian_row'] = n is not None
        if n is not None:
            screenshot('ua-09b-persian-name-row')
            ua_check_now(lc, r, None, n, 'ua-09c-bulletin-persian-name', identity=good[0][2])
    # The sort pill's other value, and a selection of ten.
    page_to_top()
    pill = next((n for n in ui_nodes() if (n['desc'] or '').startswith('Sort: ')), None)
    if pill is not None:
        tap_timed(pill)
        time.sleep(1.2)
        tap_label('List order', attempts=2, exact=True)
        time.sleep(1.5)
        screenshot('ua-10-pill-list-order')
        pill = next((n for n in ui_nodes() if (n['desc'] or '').startswith('Sort: ')), None)
        if pill is not None:
            tap_timed(pill)
            time.sleep(1.2)
            tap_label('By speed', attempts=2, exact=True)
            time.sleep(1.5)
    swipe_up()
    time.sleep(1)
    rows = visible_rows()
    if len(rows) >= 6:
        long_press(rows[0])
        if tap_label('Select', attempts=2, exact=True) is not None:
            time.sleep(0.8)
            for n in rows[1:6]:
                tap_timed(n)
                time.sleep(0.4)
            swipe_up()
            for n in visible_rows()[:4]:
                tap_timed(n)
                time.sleep(0.4)
            time.sleep(1)
            screenshot('ua-11-selection')
            shell('input keyevent KEYCODE_BACK')
            time.sleep(1)
    # Night mode.
    shell('cmd uimode night yes')
    time.sleep(4)
    tap_tab_scrolling(UA_NAMES[0][:20])
    ua_shots('ua-12-dark')
    shell('cmd uimode night no')
    time.sleep(4)
    # Large text (Android's font size 1.3).
    shell('settings put system font_scale 1.3')
    time.sleep(5)
    back_to_proxy_screen()
    screenshot('ua-13-font13-screen')
    tap_tab_scrolling('Raydikalx Top 100')
    ua_shots('ua-13-font13')
    nodes = ui_nodes()
    rows = visible_rows(nodes)
    if rows:
        long_press(rows[min(1, len(rows) - 1)])
        time.sleep(1)
        screenshot('ua-13-font13-menu')
        shell('input keyevent KEYCODE_BACK')
        time.sleep(1)
    shell('settings put system font_scale 1.0')
    time.sleep(5)
    back_to_proxy_screen()
    # A small screen: 360 x 640 dp.
    shell('wm size 720x1280')
    shell('wm density 320')
    SCREEN[0], SCREEN[1] = 720, 1280
    time.sleep(6)
    back_to_proxy_screen()
    screenshot('ua-14-small-screen')
    tap_tab_scrolling('Raydikalx Top 100')
    ua_shots('ua-14-small')
    # The long name's Check Now bulletin on a narrow screen: two lines of text for the name and the answer.
    page_to_top()
    n = reveal_row(UA_PROXY_NAME)
    if n is not None:
        ua_check_now(lc, r, ui_nodes(), n, 'ua-14-small-bulletin-long-name', identity=r.get('named_identity'))
    else:
        r['ua-14-small-bulletin-long-name'] = 'row not found'
        screenshot('ua-14-small-no-row')
    rows = visible_rows()
    if len(rows) >= 3:
        long_press(rows[0])
        if tap_label('Select', attempts=2, exact=True) is not None:
            time.sleep(0.8)
            tap_timed(rows[1])
            time.sleep(0.4)
            screenshot('ua-14-small-selection')
            shell('input keyevent KEYCODE_BACK')
            time.sleep(1)
    shell('wm size reset')
    shell('wm density reset')
    m = re.search(r'(\d+)x(\d+)', shell('wm size'))
    if m:
        SCREEN[0], SCREEN[1] = int(m.group(1)), int(m.group(2))
    time.sleep(6)
    back_to_proxy_screen()
    # Landscape, a phone turned (Telegram turns its screens; the login screen under this one may not).
    shell('settings put system accelerometer_rotation 0')
    shell('settings put system user_rotation 1')
    time.sleep(4)
    nodes = ui_nodes()  # turned or not, as the screen's own nodes reach: wider than tall when turned
    extent = [max((n['b'][2] for n in nodes), default=0), max((n['b'][3] for n in nodes), default=0)]
    r['landscape_extent'] = extent
    if extent[0] > extent[1]:
        SCREEN[0], SCREEN[1] = SCREEN[1], SCREEN[0]
        back_to_proxy_screen()
        tap_tab_scrolling('Raydikalx Top 100')
        ua_shots('ua-16-landscape')
        SCREEN[0], SCREEN[1] = SCREEN[1], SCREEN[0]
    else:
        screenshot('ua-16-landscape-not-turned')
    shell('settings put system user_rotation 0')
    time.sleep(4)
    back_to_proxy_screen()
    # The add sheet of a list with a long name (not added).
    view(named_list_link('perf-4.txt', UA_NAMES[1]))
    time.sleep(6)
    screenshot('ua-15-add-sheet-long-name')
    shell('input keyevent KEYCODE_BACK')
    time.sleep(2)
    step('uiaudit', **r)
    return state


DEAD_HOSTS = ['d1.dead.invalid', 'd2.dead.invalid', 'd3.dead.invalid', 'd4.dead.invalid']
MY_DEAD_LINKS = ['tg://proxy?server=m1.dead.invalid&port=443&secret=dd' + '0' * 30 + 'e1',
                 'tg://proxy?server=m2.dead.invalid&port=443&secret=dd' + '0' * 30 + 'e2']
REMOVE_ROW_RX = re.compile(r'^Remove (\d+) Unavailable Prox(y|ies)$')


def ids_by_host(st, hosts_wanted):
    """host -> identity, from the saved state (any list)."""
    out = {}
    for l in st.get('lists', []):
        for m in l.get('members', []):
            h = m['id'].split('|')[1]
            if h in hosts_wanted:
                out[h] = m['id']
    return out


def list_titled(st, title):
    return next((l for l in st.get('lists', []) if (l.get('title') or l.get('providerTitle')) == title), None)


def remove_row(nodes=None):
    """Round 16: the "Remove N Unavailable Proxies" row of the shown page (not a page's copy with no size)."""
    nodes = ui_nodes() if nodes is None else nodes
    return next((n for n in nodes if REMOVE_ROW_RX.match((n['text'] or '').strip())
                 and n['b'][2] > n['b'][0] and n['b'][3] > n['b'][1]), None)


def find_remove_row(tries=6):
    """The row, brought where a finger reaches it: the page is moved toward its end a little at a time."""
    for i in range(tries):
        n = remove_row()
        if n is not None and center(n)[1] < SCREEN[1] * 0.88:
            return n
        shell(f'input swipe {SCREEN[0] // 2} {int(SCREEN[1] * 0.75)} {SCREEN[0] // 2} {int(SCREEN[1] * 0.45)} 900')
        time.sleep(1.2)
    return None


def wait_fail_streaks(ids, want, seconds, tag):
    """Polls the saved state until every proxy of ids has a failStreak of at least `want`; returns host -> failStreak."""
    end = time.time() + seconds
    fs = {}
    while True:
        st = dump_state(read_prefs()[1], tag)
        fs = {h: (st.get('proxies', {}).get(i) or {}).get('failStreak') for h, i in ids.items()}
        if all((v or 0) >= want for v in fs.values()) or time.time() > end:
            return fs, st
        time.sleep(4)


def sized(nodes):
    """Nodes with a size: copies of the pages next to the shown one are in the dump with (0, 0, 0, 0) (round 15)."""
    return [n for n in nodes if n['b'][2] > n['b'][0] and n['b'][3] > n['b'][1]]


def tap_sized(label, attempts=3):
    """tap_label for a label that the pages next to the shown one have too (a card's "Edit")."""
    for _ in range(attempts):
        n = find(sized(ui_nodes()), label, exact=True)
        if n is not None:
            log('tapped', repr(label), 'at', center(n))
            return tap_timed(n)
        time.sleep(1.5)
    return None


def remove_dialog(r, key, shot):
    """Taps the row, keeps the dialog's texts, and taps Remove. Returns the device time of the tap on Remove."""
    n = find_remove_row()
    if n is None:
        return None
    tap_timed(n)
    time.sleep(1.5)
    nodes = ui_nodes()
    screenshot(shot)
    r[key + '_dialog'] = [t for t in ui_texts(nodes) if t and len(t) > 3][:8]
    b = find(sized(nodes), 'Remove', exact=True)
    if b is None:
        return None
    r[key + '_remove_bounds'] = b['b']  # its colour is read from the picture afterwards (red, as Delete All Proxies)
    return tap_timed(b)


def scenario_round16(state, lc):
    """Round 16 (H4, PLAN §3.3, REVIEW R16/R169): "Remove unavailable". A list of 4 dead proxies (d1 pinned, d2 saved to
    My Proxies too): after their first checks the tab shows "Remove 3 Unavailable Proxies"; the dialog says what stays;
    Remove with Undo, then for good; d2 stays in My Proxies, d3 and d4 leave the app, d1 (pinned) stays; Edit List
    restores them. Then My Proxies: two dead proxies pasted there and d2: removed from My Proxies (d2 stays in its list).
    On a build without it (before round 16) it stops after the checks and records what the rows and the state say."""
    r = {}
    r['dead_added'] = add_via_sheet(named_list_link('dead.txt', 'Dead list'), 'r16-add')
    time.sleep(2)
    tap_tab_scrolling('Dead list')
    page_to_top()
    st = dump_state(read_prefs()[1], 'r16-dead')
    ids = ids_by_host(st, DEAD_HOSTS)
    dead = list_titled(st, 'Dead list') or {}
    r['dead_members'] = hosts(dead)
    screenshot('r16-01-dead-tab')
    for host, action, key in (('d1.dead.invalid', 'Pin', 'pinned_d1'), ('d2.dead.invalid', 'Save to My Proxies', 'saved_d2')):
        n = reveal_row(host + ':443')
        r[key] = False
        if n is not None:
            long_press(n)
            r[key] = tap_label(action, attempts=2, exact=True) is not None
            time.sleep(2)
    # Each dead proxy fails a first check and a second try (>= 5 s later): one stored failure each (SPEC §5.4).
    fs, st = wait_fail_streaks({h: ids[h] for h in DEAD_HOSTS if h in ids}, 1, 150, 'r16-checks')
    r['fail_streaks_after_first_checks'] = fs
    time.sleep(3)
    page_to_top()
    n = find_remove_row()
    screenshot('r16-02-dead-tab-checked')
    nodes = ui_nodes()
    r['rows_status'] = {}
    for h in DEAD_HOSTS:
        t = next((x for x in nodes if (x['text'] or '').strip() == h + ':443'), None)
        r['rows_status'][h] = row_status(nodes, t)[0] if t is not None else None
    r['row'] = (n or {}).get('text')
    if n is None:
        r['before_round16'] = True  # no such row in this build
        step('round16', ok=False, **r)
        return state
    # The dialog, Remove, and Undo from the bulletin.
    t_rm = remove_dialog(r, 'first', 'r16-03-dialog')
    r['first_removed'] = t_rm is not None
    time.sleep(0.6)
    seen, undone = undo_now('r16-04-bulletin-undo', title='3 unavailable proxies removed')
    r['bulletin_seen'], r['undo_tapped'] = seen, undone
    time.sleep(4.5)  # saved 3 s after a change
    st = dump_state(read_prefs()[1], 'r16-after-undo')
    dead = list_titled(st, 'Dead list') or {}
    r['after_undo'] = {'members': sorted(hosts(dead)), 'deleted': dead.get('deleted')}
    time.sleep(1)
    n = find_remove_row()
    r['row_after_undo'] = (n or {}).get('text')
    # For good.
    t_rm = remove_dialog(r, 'second', 'r16-05-dialog-again')
    time.sleep(1.0)
    screenshot('r16-06-bulletin')
    r['second_bulletin'] = [t for t in texts_now() if 'removed' in t or 'add them back' in t or 'add it back' in t]
    time.sleep(4.5)
    st = dump_state(read_prefs()[1], 'r16-removed')
    dead = list_titled(st, 'Dead list') or {}
    my = next((l for l in st.get('lists', []) if l.get('id') == 'my'), {})
    prox = st.get('proxies', {})
    r['removed'] = {'members': hosts(dead), 'deleted': dead.get('deleted'),
                    'd2_in_my_proxies': 'd2.dead.invalid' in hosts(my), 'd2_kept': ids.get('d2.dead.invalid') in prox,
                    'd3_left_app': ids.get('d3.dead.invalid') not in prox, 'd4_left_app': ids.get('d4.dead.invalid') not in prox,
                    'd1_pinned_kept': (prox.get(ids.get('d1.dead.invalid')) or {}).get('pinned')}
    page_to_top()
    screenshot('r16-07-after-remove')
    r['row_after_remove'] = (remove_row() or {}).get('text')  # d1 is pinned: none
    # Edit List: Restore 3 Deleted Proxies; the list's update brings them back.
    if tap_sized('Edit') is not None:
        time.sleep(2)
        restore = None
        for _ in range(3):
            restore = next((x for x in ui_nodes() if re.match(r'^Restore \d+ Deleted Prox', (x['text'] or '').strip())), None)
            if restore is not None:
                break
            swipe_up()
        screenshot('r16-08-edit-list-restore')
        r['restore_row'] = (restore or {}).get('text')
        if restore is not None:
            tap_timed(restore)
            time.sleep(1.2)
            screenshot('r16-09-restored')
        shell('input keyevent KEYCODE_BACK')
        time.sleep(1.5)
        if find(ui_nodes(), 'Discard', exact=True) is not None:
            tap_label('Discard', attempts=1, exact=True)
            time.sleep(1)
    end = time.time() + 60
    while True:
        st = dump_state(read_prefs()[1], 'r16-restored')
        dead = list_titled(st, 'Dead list') or {}
        if len(hosts(dead)) == 4 or time.time() > end:
            break
        time.sleep(4)
    r['after_restore'] = {'members': sorted(hosts(dead)), 'deleted': dead.get('deleted')}
    # My Proxies: two dead proxies pasted there, and d2 (saved there, and in its list).
    tap_tab_scrolling('My Proxies')
    page_to_top()
    if tap_sized('Add Proxy') is not None and tap_label('Paste Links', attempts=2, exact=True) is not None:
        time.sleep(1.5)
        type_text(MY_DEAD_LINKS[0] + ' ' + MY_DEAD_LINKS[1])
        time.sleep(1)
        tap_label('Add', attempts=2, exact=True)
        time.sleep(2.5)
    st = dump_state(read_prefs()[1], 'r16-my-pasted')
    my_ids = ids_by_host(st, ['m1.dead.invalid', 'm2.dead.invalid'])
    r['my_pasted'] = sorted(my_ids)
    fs, st = wait_fail_streaks(my_ids, 1, 150, 'r16-my-checks')
    r['my_fail_streaks'] = fs
    time.sleep(3)
    n = find_remove_row()
    screenshot('r16-10-my-proxies-row')
    r['my_row'] = (n or {}).get('text')
    if n is not None:
        remove_dialog(r, 'my', 'r16-11-my-dialog')
        time.sleep(1.0)
        screenshot('r16-12-my-bulletin')
        time.sleep(4.5)
        st = dump_state(read_prefs()[1], 'r16-my-removed')
        my = next((l for l in st.get('lists', []) if l.get('id') == 'my'), {})
        dead = list_titled(st, 'Dead list') or {}
        prox = st.get('proxies', {})
        r['my_removed'] = {'my_members': hosts(my), 'm1_left_app': my_ids.get('m1.dead.invalid') not in prox,
                           'm2_left_app': my_ids.get('m2.dead.invalid') not in prox,
                           'd2_still_in_its_list': 'd2.dead.invalid' in hosts(dead), 'd2_out_of_my': 'd2.dead.invalid' not in hosts(my)}
        screenshot('r16-13-my-after')
    ok = (r.get('row') == 'Remove 3 Unavailable Proxies' and r.get('bulletin_seen')
          and r.get('after_undo', {}).get('members') == sorted(DEAD_HOSTS) and r.get('after_undo', {}).get('deleted') == 0
          and r.get('removed', {}).get('members') == ['d1.dead.invalid'] and r['removed'].get('deleted') == 3
          and r['removed'].get('d2_in_my_proxies') and r['removed'].get('d2_kept') and r['removed'].get('d3_left_app')
          and r['removed'].get('d4_left_app') and r['removed'].get('d1_pinned_kept') and r.get('row_after_remove') is None
          and r.get('restore_row') == 'Restore 3 Deleted Proxies' and r.get('after_restore', {}).get('members') == sorted(DEAD_HOSTS)
          and r.get('my_row') == 'Remove 3 Unavailable Proxies'
          and all(r.get('my_removed', {}).get(k) for k in ('m1_left_app', 'm2_left_app', 'd2_still_in_its_list', 'd2_out_of_my')))
    step('round16', ok=bool(ok), **r)
    return dump_state(read_prefs()[1], 'r16-end')


def scenario_m5curator(state, lc):
    """M5 part 1 (SPEC §7.2 to §7.4), before login: a list that names a channel (profile-channel) shows it on its card
    as a plain claim, grey "via @Raydikalx" with nothing to tap, not "Curated by"; and nothing is asked of Telegram (no
    curator check in the app's log). The saved state names the channel and has no check."""
    r = {}
    t0 = device_ms()
    r['added'] = add_via_sheet(named_list_link('curated.txt', 'Curated test'), 'm5-add')
    time.sleep(2)
    tap_tab_scrolling('Curated test')
    page_to_top()
    time.sleep(2)
    nodes = ui_nodes()
    screenshot('m5-01-card-via')
    via = next((n for n in sized(nodes) if (n['text'] or '').strip() == 'via @Raydikalx'), None)
    r['via_line'] = via is not None
    r['via_bounds'] = via['b'] if via else None
    r['via_clickable'] = via['clickable'] if via else None
    r['curated_line'] = any('Curated by' in (n['text'] or n['desc'] or '') for n in nodes)
    source = next((n for n in sized(nodes) if 'githubusercontent.com' in (n['text'] or '')), None)
    r['under_the_source'] = bool(via and source and via['b'][1] >= source['b'][3] - 2)
    st = dump_state(read_prefs()[1], 'm5-state')
    l = list_titled(st, 'Curated test') or {}
    r['saved'] = {k: l.get(k) for k in ('providerChannel', 'curatorVerified', 'curatorChannel', 'curatorCheckedAt')}
    time.sleep(3)
    r['curator_checks_in_log'] = len(lc.lines_since(t0, r'proxy lists: (checking the curator|curator check)'))
    # The other tabs keep their cards as they were: the top 100 list names no channel, so no line there.
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    time.sleep(1.5)
    r['no_line_without_channel'] = not any((n['text'] or '').startswith('via @') or 'Curated by' in (n['text'] or '') for n in sized(ui_nodes()))
    screenshot('m5-02-card-without-channel')
    ok = (r['via_line'] and not r['curated_line'] and r['under_the_source'] and r['curator_checks_in_log'] == 0
          and r['saved'].get('providerChannel') == 'Raydikalx' and not r['saved'].get('curatorVerified')
          and not r['saved'].get('curatorCheckedAt') and r['no_line_without_channel'])
    step('m5curator', ok=bool(ok), **r)
    return state


def android_encode(s):
    """Android's Uri.encode: letters, digits and _-!.~'()* stay; the rest is %XX."""
    return urllib.parse.quote(s, safe="-_.!~*'()")


def rfc3986_encode(s):
    """The core's QueryParams.encode (SPEC §2 rule 1, R178): only RFC 3986 unreserved characters stay."""
    return urllib.parse.quote(s, safe='-_.~')


def scenario_m5share(state, lc):
    """M5 part 2a (SPEC §2, §5.7, §7.3), before login. (1) A proxy's link copied from the open top-100 list carries the
    list's address (list=), before any name, and no channel= (its curator is not verified). (2) A proxy link with list=
    opens a sheet that says "From a list at raw.githubusercontent.com" and offers "Add the Whole List" (a text button:
    Connect Proxy stays the sheet's only Button); that opens the list's own sheet, and adding there adds the list."""
    r = {}
    top = the_list(state) or {}
    enc = rfc3986_encode(top.get('sourceValue') or '')
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    swipe_up()
    time.sleep(1)
    cur = ':'.join(current_key().split(':')[:2])
    rows = [n for n in visible_rows() if (n['text'] or '').strip() != cur]
    r['row'] = rows[0]['text'] if rows else None
    if rows:
        long_press(rows[0])
        if tap_label('Copy Link', attempts=2, exact=True) is not None:
            time.sleep(0.5)
            # Scrolling: other scenarios (listedit's "Mine") may have pushed "+ New List" off the strip (run 50677082642).
            if tap_tab_scrolling('New List') is not None and tap_label('Add Proxy List', attempts=2, exact=True) is not None:
                time.sleep(1.5)
                shell('input keyevent 279')  # paste
                time.sleep(1)
                pasted = [x for x in texts_now() if 'server=' in x]
                link = pasted[0] if pasted else ''
                r['copied'] = link
                r['copied_has_list'] = bool(enc) and ('&list=' + enc) in link
                r['list_before_name'] = '&name=' not in link or link.index('&list=') < link.index('&name=')
                r['no_channel'] = 'channel=' not in link
                screenshot('m5s-01-copied-link')
                tap_label('Cancel', attempts=2, exact=True)
                time.sleep(1)
    curated = PERF_BASE + 'curated.txt'
    # R177: the list's own link starts with list= and carries one of its proxies: the list's sheet opens, not the proxy's.
    carrying = ('https://t.me/proxy?list=' + rfc3986_encode(curated) + '&name=' + rfc3986_encode('Curated test')
                + '&server=c1.dead.invalid&port=443&secret=dd' + '0' * 30 + 'c1')
    view(carrying)
    texts = []
    for _ in range(20):
        time.sleep(1.5)
        texts = texts_now()
        if any('proxies' in x and 'from' in x for x in texts) or any("Can't" in x for x in texts):
            break
    screenshot('m5s-00-list-link-with-proxy')
    r['carrying_sheet'] = [x for x in texts if 'Curated' in x or 'proxies' in x or 'Connect' in x][:4]
    r['carrying_opens_list'] = 'Curated test' in texts and any('proxies' in x and 'from' in x for x in texts)
    r['carrying_no_proxy_sheet'] = not any(x == 'Connect Proxy' or x.startswith('From a list at') for x in texts)
    shell('input keyevent KEYCODE_BACK')
    time.sleep(1.5)
    proxy = ('tg://proxy?server=share1.invalid&port=443&secret=dd' + '0' * 30 + 'f1&list=' + android_encode(curated)
             + '&name=' + android_encode('Shared One'))
    before = len([l for l in dump_state(read_prefs()[1], 'm5s-before').get('lists', []) if l.get('sourceType') == 'url'])
    view(proxy)
    time.sleep(3)
    nodes = ui_nodes()
    screenshot('m5s-02-proxy-sheet')
    texts = ui_texts(nodes)
    r['sheet_title'] = 'Shared One' in texts
    r['from_line'] = 'From a list at raw.githubusercontent.com' in texts
    r['buttons'] = len([n for n in sized(nodes) if n['cls'] == 'android.widget.Button'])
    whole = find(sized(nodes), 'Add the Whole List', exact=True)
    r['whole_list_button'] = whole is not None
    if whole is not None:
        tap_timed(whole)
        texts = []
        for _ in range(20):
            time.sleep(1.5)
            texts = texts_now()
            if any('proxies' in x and 'from' in x for x in texts) or any('already in your lists' in x for x in texts):
                break
        screenshot('m5s-03-list-sheet')
        r['list_sheet'] = [x for x in texts if 'proxies' in x or 'Curated' in x or 'already' in x][:4]
        b = sheet_button(ui_nodes())
        if b is not None:
            tap_timed(b)
        st = {}
        for _ in range(20):
            time.sleep(1.5)
            st = dump_state(read_prefs()[1], 'm5s-added')
            if len([l for l in st.get('lists', []) if l.get('sourceType') == 'url']) > before:
                break
        l = list_titled(st, 'Curated test') or {}
        r['added'] = bool(l)
        r['added_channel'] = l.get('providerChannel')
        time.sleep(2)
        screenshot('m5s-04-added')
    # R177: Share List Link of a list none of whose proxies answered (the test list's are dead): tg://proxy?list=…,
    # never https://t.me/proxy?… without a server.
    if r.get('added') and tap_tab_scrolling('Curated test') is not None:
        page_to_top()
        time.sleep(1)
        if tap_label('Share', attempts=2, exact=True) is not None:
            time.sleep(1.2)
            if tap_label('Share List Link', attempts=2, exact=True) is not None:
                time.sleep(2.5)
                screenshot('m5s-05-share-no-proxy')
                r['shared_without_proxy'] = next((x for x in texts_now() if 'proxy?list=' in x), None)
                shell('input keyevent KEYCODE_BACK')
                time.sleep(1.5)
    r['shared_tg_form'] = (r.get('shared_without_proxy') or '').startswith('tg://proxy?list=' + rfc3986_encode(curated)) \
        and 'server=' not in (r.get('shared_without_proxy') or '')
    # R180: a proxy link that is not valid says so (as Telegram Desktop does) instead of opening a username.
    for key, link in (('no_port', 'https://t.me/proxy?server=r180.invalid&secret=dd' + '0' * 32),
                      ('webproxy', 'https://t.me/webproxy?server=bad%20host&secret=' + '0' * 32)):
        view(link)
        r['invalid_' + key] = seen_soon(lambda x: 'This proxy link is not valid' in x, 6)
        screenshot('m5s-06-invalid-' + key)
        time.sleep(1)
    ok = (r.get('copied_has_list') and r.get('list_before_name') and r.get('no_channel') and r.get('sheet_title')
          and r.get('from_line') and r.get('buttons') == 1 and r.get('whole_list_button') and r.get('added')
          and r.get('added_channel') == 'Raydikalx' and r.get('carrying_opens_list') and r.get('carrying_no_proxy_sheet')
          and r.get('shared_tg_form') and r.get('invalid_no_port') and r.get('invalid_webproxy'))
    step('m5share', ok=bool(ok), **r)
    return dump_state(read_prefs()[1], 'm5s-end')


CARD_BUTTONS = ('ADD PROXY LIST', 'OPEN LIST')
# The made-up posts of the debug preview (ProxyListCardsPreview.buildPosts), each by the words it starts with.
CARD_POSTS = (('channel', 'New list, tested every hour'), ('bot', 'Raydikalx Fast'), ('forward', 'From the channel'),
              ('group', 'In a group'), ('yours', 'Already yours'), ('channel-source', 'Channel source'),
              ('other-link', 'Read more'), ('old-form', 'Old form'), ('proxy-with-list', 'One proxy'))


def swipe_down():
    w, h = SCREEN
    shell(f'input swipe {w // 2} {int(h * 0.3)} {w // 2} {int(h * 0.85)} 400')
    time.sleep(1.5)


def save_ui(name):
    """The raw uiautomator dump of the screen, kept with the run's files (what the tests read, as the device gave it)."""
    out = shell('rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml', timeout=60)
    i = out.find('<?xml')
    with open(os.path.join(OUT, name + '.xml'), 'w', encoding='utf-8') as f:
        f.write(out[i:] if i >= 0 else out)


def card_cells(nodes, at_end=False, at_start=False):
    """The made-up posts whose bubble is wholly on screen: {post: (card button text or None, button node)}. A bubble is
    the smallest node whose text has the post's words; the bubble's accessibility exposes the card's button as a
    virtual Button inside it. A bubble cut by the edge of the list is left for another screen; at the start of the list
    (at_start) the first bubble begins at the top edge, and at its end (at_end) the last one ends at the bottom edge,
    and those are whole."""
    nodes = sized(nodes)
    if not nodes:
        return {}
    def inside(a, b):
        return a[0] >= b[0] and a[1] >= b[1] and a[2] <= b[2] and a[3] <= b[3]
    def area(n):
        return (n['b'][2] - n['b'][0]) * (n['b'][3] - n['b'][1])
    # The list's own edges: a bubble that reaches one is cut. (Run 50679633114: the title's bottom, 254, was taken
    # for the top, and a bubble cut under the action bar, which ends at 299, counted as whole, without its button.)
    lst = next((n for n in nodes if n['cls'].endswith('RecyclerView')), None)
    bar = next((n for n in nodes if (n['text'] or '').strip() == 'Proxy List cards (debug)'), None)
    top = lst['b'][1] if lst else (bar['b'][3] if bar else 0)
    bottom = lst['b'][3] if lst else max(n['b'][3] for n in nodes)
    buttons = [n for n in nodes if n['cls'] == 'android.widget.Button' and (n['text'] or '').strip() in CARD_BUTTONS]
    out = {}
    for post, words in CARD_POSTS:
        found = [n for n in nodes if n['cls'] != 'android.widget.Button' and words in (n['desc'] or n['text'] or '')]
        if not found:
            continue
        cell = min(found, key=area)
        if (cell['b'][1] <= top + 2 and not at_start) or (cell['b'][3] >= bottom - 2 and not at_end):
            continue  # cut by the action bar or the bottom: its button may be out of view
        b = next((x for x in buttons if inside(x['b'], cell['b'])), None)
        out[post] = (b['text'].strip() if b else None, b)
    return out


def scenario_m5cards(state, lc):
    """M5 part 2 (H11, SPEC §12.1 to §12.3), before login, on the debug build's preview of Proxy List cards: the real
    chat bubble (ChatMessageCell) draws made-up posts, since chats need an account (test accounts are disabled).
    (1) Cards: a channel post, a bot's tg://proxy?list= button, a forward and a group message get ADD PROXY LIST; a list
    the user has says OPEN LIST; a channel source and another link get no card. (2) A tap on the channel post's card
    opens the add sheet: "Posted by @Raydikalx", then, once the list is downloaded and names that channel, "Curated by
    @Raydikalx" with a check. (3) Add: the list keeps the post as evidence (curatorPostedBy); before login there is no
    curator check, so it is saved unverified. (4) The card says OPEN LIST now and opens the list's tab; so does the bot's
    button. The card text itself (title, "Posted by") is drawn on a canvas: the screenshots show it."""
    r = {}
    curated = PERF_BASE + 'curated.txt'
    st0 = dump_state(read_prefs()[1], 'm5c-before')
    r['curated_before'] = bool(list_titled(st0, 'Curated test'))
    view('tg://debug_proxy_cards?list=' + android_encode(curated))
    time.sleep(3)
    nodes = ui_nodes()
    screenshot('m5c-01-cards')
    save_ui('m5c-01-cards')
    r['screen'] = 'Proxy List cards (debug)' in ui_texts(nodes)
    # What the dump has in and around the first bubble (to read the card's button the way a screen reader does).
    r['nodes_top'] = [(n['cls'].split('.')[-1], (n['text'] or '')[:40], (n['desc'] or '')[:60], n['b']) for n in sized(nodes)
                      if n['b'][1] < 1100][:25]
    seen = {}
    at_end = False
    def places(ns):
        return sorted(n['b'] for n in sized(ns) if n['cls'] != 'android.widget.Button'
                      and any(w in (n['desc'] or n['text'] or '') for _, w in CARD_POSTS))
    for i in range(16):
        for post, (text, _) in card_cells(nodes, at_end, at_start=(i == 0)).items():  # it opens at its start
            seen.setdefault(post, text)
        if len(seen) == len(CARD_POSTS):
            break
        before = places(nodes)
        swipe_up_small()
        nodes = ui_nodes()
        at_end = places(nodes) == before  # the list did not move: its end is on screen
        if i == 0:
            screenshot('m5c-02-cards-lower')
        if at_end:
            screenshot('m5c-02b-cards-end')  # the withdrawn t.me/proxylist form and a proxy with its list: no card
    r['list_end_reached'] = at_end
    r['cards'] = seen
    # Back to the top (until a swipe moves nothing), then the channel post's card.
    nodes = ui_nodes()
    for _ in range(8):
        before = places(nodes)
        swipe_down()
        nodes = ui_nodes()
        if places(nodes) == before:
            break
    post = card_cells(nodes, at_start=True).get('channel')
    if post and post[1] is not None:
        tap_timed(post[1])
        time.sleep(1)
        r['sheet_posted_by_early'] = 'Posted by @Raydikalx' in texts_now()
        for _ in range(20):
            time.sleep(1.5)
            if any('proxies' in x and 'from' in x for x in texts_now()):
                break
        time.sleep(1)
        nodes = ui_nodes()
        texts = ui_texts(nodes)
        screenshot('m5c-03-sheet')
        r['sheet_title'] = 'Curated test' in texts
        r['sheet_curated'] = any(x.startswith('Curated by @Raydikalx') for x in texts)
        r['sheet_lines'] = [x for x in texts if 'Raydikalx' in x or 'proxies' in x][:4]
        b = sheet_button(nodes)
        if b is not None:
            tap_timed(b)
        st = {}
        for _ in range(20):
            time.sleep(1.5)
            st = dump_state(read_prefs()[1], 'm5c-added')
            if list_titled(st, 'Curated test'):
                break
        l = list_titled(st, 'Curated test') or {}
        r['saved'] = {k: l.get(k) for k in ('providerChannel', 'curatorPostedBy', 'curatorVerified', 'curatorCheckedAt')}
        time.sleep(2.5)
        screenshot('m5c-04-open-list')
        post = card_cells(ui_nodes(), at_start=True).get('channel')  # the sheet closed over the list's start
        r['after_add'] = post[0] if post else 'missing'
        if post and post[1] is not None:
            tap_timed(post[1])
            time.sleep(2.5)
            nodes = ui_nodes()
            texts = ui_texts(nodes)
            screenshot('m5c-05-list-tab')
            r['opened_list'] = 'via @Raydikalx' in texts
            # Its tab is the selected one, on screen (only tabs on screen are in the dump).
            r['opened_tab'] = selected_tab(nodes)
            shell('input keyevent KEYCODE_BACK')
            time.sleep(2)
        # The bot's button (an inline button under its post) opens the list as well, now that it is added.
        bot = next((n for n in sized(ui_nodes()) if (n['text'] or '').strip() == 'Add the list'), None)
        r['bot_button_seen'] = bot is not None
        if bot is not None:
            tap_timed(bot)
            time.sleep(2.5)
            r['bot_opened_list'] = 'via @Raydikalx' in texts_now()
            screenshot('m5c-06-bot-button')
            shell('input keyevent KEYCODE_BACK')
            time.sleep(2)
    shell('input keyevent KEYCODE_BACK')
    time.sleep(1.5)
    saved = r.get('saved') or {}
    c = r['cards']
    ok = (not r['curated_before'] and r['screen'] and len(c) == len(CARD_POSTS)
          and all(c.get(p) == 'ADD PROXY LIST' for p in ('channel', 'bot', 'forward', 'group')) and c.get('yours') == 'OPEN LIST'
          and c.get('channel-source') is None and c.get('other-link') is None
          and c.get('old-form') is None and c.get('proxy-with-list') is None  # R176: @proxylist's link; a proxy
          and r.get('sheet_title') and r.get('sheet_curated') and saved.get('curatorPostedBy') == 'Raydikalx'
          and saved.get('providerChannel') == 'Raydikalx' and not saved.get('curatorVerified') and not saved.get('curatorCheckedAt')
          and r.get('after_add') == 'OPEN LIST' and r.get('opened_list') and (r.get('opened_tab') or '').startswith('Curated test')
          and r.get('bot_opened_list'))
    step('m5cards', ok=bool(ok), **r)
    return dump_state(read_prefs()[1], 'm5c-end')


def scenario_slownet(state, lc):
    """Round 12, "it keeps disconnecting and reconnecting on some networks": Auto-switch at 5 s on a slow network
    (the emulator's own network delay), after a short loss. Counts the switches the app makes in 3 minutes."""
    r = {}
    good = best_working(state)
    if not good:
        step('slownet', ok=False, error='no working proxy')
        return state
    connect_good(lc, good[0][2], '50-slownet-good')
    tap_tab('My Proxies')
    page_to_top()
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = set_rotation_timeout_index(0)
    t = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    r['connected_before_ms'] = (lambda c: c - t if c else None)(wait_connected(lc, t, 60))
    r['delay_reply'] = adb('emu', 'network', 'delay', '1500').stdout.decode('utf-8', 'replace').strip()[:80]
    time.sleep(3)
    start_key = current_key()
    t0 = device_ms()
    airplane(True)
    time.sleep(4)
    airplane(False)
    changes = []
    last = start_key
    end = time.time() + 180
    while time.time() < end:
        k = current_key()
        if k != last:
            changes.append({'t_ms': device_ms() - t0, 'to': k})
            last = k
        time.sleep(2)
    r['delay_off_reply'] = adb('emu', 'network', 'delay', 'none').stdout.decode('utf-8', 'replace').strip()[:80]
    screenshot('51-slownet-after')
    states = [(tt - t0, re.search(STATE_RX, l).group(0)) for tt, l in lc.lines_since(t0, STATE_RX)]
    ev = app_events(lc, t0)
    r.update(switches=len(changes), changes=changes[:20], state_changes=states[:40],
             first_connected_ms=next((tt for tt, s in states if s.endswith('-> 3')), None),
             rounds=sum(1 for _, e in ev if e.startswith('auto-switch round (')),
             checks_started=sum(1 for _, e in ev if e.startswith('check ') and 'started' in e),
             app_log=ev[:40])
    step('slownet', **r)
    return state


def uptime_s():
    return float(shell('cat /proc/uptime').split()[0])


def r24_links(n):
    """MTProto links of the list (the build under test may not know list links): rebuilt from server, port, secret."""
    url = list_url()
    body = urllib.request.urlopen(urllib.request.Request(url, headers={'User-Agent': 'emulator-test'}), timeout=30).read().decode()
    out = []
    for m in re.finditer(r'server=([A-Za-z0-9.\-]+)&port=(\d+)&secret=([0-9a-fA-F]+)', body):
        out.append('tg://proxy?server=%s&port=%s&secret=%s' % m.groups())
        if len(out) == n:
            break
    return out


def checks_started(lc, since):
    return len(lc.lines_since(since, r'engine proxy check -?\d+ on session'))


def r24_flow(label, apk, lc_holder, links):
    """SPEC §5.4 / REVIEW R24: are proxies checked when the proxy screen opens after a reboot?"""
    res = {'apk': label}
    adb('uninstall', PKG, timeout=120)
    r = adb('install', '-g', apk, timeout=300)
    res['install'] = (r.stdout + r.stderr).decode('utf-8', 'replace').strip()[-60:]
    lc = Logcat(f'logcat-r24-{label}.txt')
    lc_holder.append(lc)
    t = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    wait_connected(lc, t, 60)
    tap_label('Start Messaging', attempts=5, name=f'r24-{label}-intro')
    time.sleep(4)
    for i in range(3):
        connect_link(links[i], f'r24-{label}-add{i}')
        time.sleep(3)
    while uptime_s() < 300:  # the check times written before the reboot must be later than the uptime after it
        time.sleep(5)
    res['uptime_at_check_s'] = round(uptime_s())
    t_open = open_proxy_screen()
    time.sleep(25)
    res['checks_on_open_before_reboot'] = checks_started(lc, t_open) if t_open else None
    screenshot(f'r24-{label}-1-checked')
    shell('input keyevent KEYCODE_BACK')
    time.sleep(2)
    connect_link(links[3], f'r24-{label}-add3')  # SharedConfig.saveProxyList writes the three check times
    time.sleep(4)
    dump_state(read_prefs()[1], f'r24-{label}-before-reboot')
    lc.close()
    adb('reboot', timeout=60)
    time.sleep(10)
    adb('wait-for-device', timeout=300)
    for _ in range(120):
        if shell('getprop sys.boot_completed').strip() == '1':
            break
        time.sleep(3)
    time.sleep(8)
    for cmd in ('input keyevent KEYCODE_WAKEUP', 'wm dismiss-keyguard', 'input keyevent 82'):
        shell(cmd)  # the lock screen after a reboot would hide the app
        time.sleep(1)
    res['uptime_after_boot_s'] = round(uptime_s())
    lc2 = Logcat(f'logcat-r24-{label}-after-reboot.txt')
    lc_holder.append(lc2)
    while uptime_s() < 135:  # past the 2 minutes in which ProxyListActivity checks nothing at all (time 0)
        time.sleep(5)
    t = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    wait_connected(lc2, t, 60)
    tap_label('Start Messaging', attempts=5, name=f'r24-{label}-intro2')
    time.sleep(5)
    res['uptime_at_open_after_reboot_s'] = round(uptime_s())
    t_open2 = open_proxy_screen()
    time.sleep(25)
    res['checks_on_open_after_reboot'] = checks_started(lc2, t_open2) if t_open2 else None
    screenshot(f'r24-{label}-2-after-reboot')
    return res


def scenario_r24(lc_holder):
    device_ms()
    links = r24_links(4)
    step('r24-links', count=len(links))
    out = {}
    for label, d in (('baseline', os.environ.get('BASELINE_APK_DIR', 'apk-baseline')), ('proxy-lists', APK_DIR)):
        apks = sorted(glob.glob(os.path.join(d, '**', '*.apk'), recursive=True))
        if not apks:
            out[label] = {'error': 'no APK in ' + d}
            continue
        out[label] = r24_flow(label, apks[0], lc_holder, links)
        log('r24', label, json.dumps(out[label]))
    step('r24', **out)


# ---------------------------------------------------------------- round 21: a proxy chosen while the first key is being made

RELAY = '203.0.113.21'  # TEST-NET-3: the lab leads it to the SOCKS5 proxy below


def socks_relay(port):
    """A SOCKS5 proxy on the runner. What the app reaches through it are Telegram's own servers, not a mock."""
    import asyncio
    import socket
    import threading

    async def pipe(r, w):
        try:
            while True:
                b = await r.read(65536)
                if not b:
                    break
                w.write(b)
                await w.drain()
        except OSError:
            pass
        finally:
            w.close()

    async def serve(r, w):
        try:
            n = (await r.readexactly(2))[1]
            await r.readexactly(n)
            w.write(b'\x05\x00')
            kind = (await r.readexactly(4))[3]
            if kind == 1:
                host = socket.inet_ntop(socket.AF_INET, await r.readexactly(4))
            elif kind == 4:
                host = socket.inet_ntop(socket.AF_INET6, await r.readexactly(16))
            else:
                host = (await r.readexactly((await r.readexactly(1))[0])).decode()
            up_r, up_w = await asyncio.wait_for(asyncio.open_connection(host, int.from_bytes(await r.readexactly(2), 'big')), 10)
            w.write(b'\x05\x00\x00\x01' + bytes(6))
            await asyncio.gather(pipe(r, up_w), pipe(up_r, w))
        except (OSError, asyncio.TimeoutError, asyncio.IncompleteReadError):
            w.close()

    async def run():
        async with await asyncio.start_server(serve, '127.0.0.1', port) as srv:
            await srv.serve_forever()

    threading.Thread(target=lambda: asyncio.run(run()), daemon=True).start()


def scenario_handshake(lc_holder):
    """A new user where Telegram is blocked; the proxy works. `link`: they open its link while the app is still trying to reach Telegram
    directly. `start`: the same proxy, set before the app starts (as after a restart). Any build, also an unmodified one."""
    device_ms()
    m = re.search(r'(\d+)x(\d+)', shell('wm size'))
    if m:
        SCREEN[0], SCREEN[1] = int(m.group(1)), int(m.group(2))
    apk = sorted(glob.glob(os.path.join(APK_DIR, '**', '*.apk'), recursive=True))[0]
    r = adb('install', '-r', '-g', apk, timeout=300)
    step('install', output=(r.stdout + r.stderr).decode('utf-8', 'replace').strip()[-200:])
    lc = Logcat()
    lc_holder.append(lc)
    socks_relay(7301)
    seconds = int(os.environ.get('SECONDS_EACH') or 60)
    if os.environ.get('CASES') == 'public':
        return handshake_public(lc, seconds, int(os.environ.get('TIMES') or 14))
    for engine in (os.environ.get('ENGINES') or 'classic,rust').split(','):
        for case in ('link', 'start') * int(os.environ.get('TIMES') or 1):
            name = 'handshake-%s-%s' % (case, engine)
            netlab('/profile', {'name': name, 'default': {'action': 'refuse'}, 'dns': [{'name': '.*', 'action': 'nxdomain'}], 'rules': [
                {'id': 'relay', 'hosts': [RELAY], 'action': 'direct', 'to': ['127.0.0.1', 7301]},
                {'id': 'tg-dc', 'cidr': ['telegram'], 'action': 'hang', 'hang_s': HANG_S}]})
            netlab('/kill', {})
            shell(f'am force-stop {PKG}')
            time.sleep(1)
            shell(f"run-as {PKG} sh -c 'rm -rf files databases shared_prefs cache no_backup; mkdir -p files shared_prefs'")
            prefs = ['<boolean name="android_mtproto_engine" value="%s" />' % ('false' if engine == 'classic' else 'true')]
            if case == 'start':
                prefs += ['<string name="proxy_ip">%s</string>' % RELAY, '<int name="proxy_port" value="1080" />', '<boolean name="proxy_enabled" value="true" />']
            push_prefs('mainconfig', ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n%s\n</map>\n" % '\n'.join(prefs)).encode())
            t0 = device_ms()
            shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
            if case == 'link':
                time.sleep(9)
                t0 = connect_link(f'tg://socks?server={RELAY}&port=1080', name + '-sheet') or device_ms()
            done = None
            end = time.time() + seconds
            while time.time() < end and not done:
                time.sleep(1.5)
                done = lc.lines_since(t0, r'account0 dc\d+ handshake: completed.*type = 0|account0: engine made the permanent key|account0: .*connection state \d -> 3')
            since = lambda rx: len(lc.lines_since(t0, r'account0 dc\d+ handshake: ' + rx))
            time.sleep(2)
            screenshot(name + '-end')
            step('handshake', case=case, engine=engine, ok=bool(done), key_after_s=done and round((done[0][0] - t0) / 1000, 1) or None,
                 watched_s=seconds, begun=since('begin'), wrong_nonce=since('invalid client nonce'), completed=since('completed'))


def handshake_public(lc, seconds, n):
    """The same through public MTProxies, as the owner's list has them: does Telegram's server see both of the two requests that a change of
    proxy sends out, and answer both? (The lab's mock does, and then every answer belongs to the request before: an endless loop.)"""
    import random
    url = 'https://raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/top100.txt'
    links = [x.strip() for x in urllib.request.urlopen(url, timeout=60).read().decode().splitlines() if 'secret=' in x]
    random.shuffle(links)
    log('public proxies:', len(links))
    for i, link in enumerate(links[:n]):
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlparse(link).query))
        secret = q['secret']
        kind = 'fake-TLS' if secret[:2].lower() == 'ee' or secret[:1] == '7' else 'padded' if secret[:2].lower() == 'dd' else 'plain'
        netlab('/profile', {'name': 'public-%d' % i, 'default': {'action': 'direct'}, 'dns': [], 'rules': [{'id': 'tg-dc', 'cidr': ['telegram'], 'action': 'hang', 'hang_s': HANG_S}]})
        netlab('/kill', {})
        shell(f'am force-stop {PKG}')
        time.sleep(1)
        shell(f"run-as {PKG} sh -c 'rm -rf files databases shared_prefs cache no_backup; mkdir -p files shared_prefs'")
        push_prefs('mainconfig', b"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n<boolean name=\"android_mtproto_engine\" value=\"false\" />\n</map>\n")
        shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
        time.sleep(9)
        t0 = connect_link('tg://proxy?' + urllib.parse.urlencode({k: q[k] for k in ('server', 'port', 'secret')}), 'public-%d' % i) or device_ms()
        done = None
        end = time.time() + seconds
        while time.time() < end and not done:
            time.sleep(1.5)
            done = lc.lines_since(t0, r'account0 dc2 handshake: completed.*type = 0')
        time.sleep(3)
        since = lambda rx: len(lc.lines_since(t0, r'account0 dc2 handshake: ' + rx))
        got = [int(re.search(r'len (\d+)', x).group(1)) for _, x in lc.lines_since(t0, r'account0, dc2, type 1\) received message len')]
        step('handshake', case='public', kind=kind, ok=bool(done), key_after_s=done and round((done[0][0] - t0) / 1000, 1) or None,
             begun=since('begin'), wrong_nonce=since('invalid client nonce'), completed=since('completed'), first_answers=got[:6])


def summary():
    lines = ['# Proxy Lists emulator run', '', 'Started ' + RESULTS['started'], '']
    for s in RESULTS['steps']:
        data = {k: v for k, v in s.items() if k not in ('step', 'timeline')}
        lines.append(f"- **{s['step']}**: `{json.dumps(data, ensure_ascii=False)[:1500]}`")
    with open(os.path.join(OUT, 'summary.md'), 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines) + '\n')
    gh = os.environ.get('GITHUB_STEP_SUMMARY')
    if gh:
        with open(gh, 'a', encoding='utf-8') as f:
            f.write('\n'.join(lines) + '\n')


# ---------------------------------------------------------------- network lab (netlab.py; the request says NETLAB=1)

NETLAB = os.environ.get('NETLAB') == '1'
NETLAB_URL = 'http://127.0.0.1:18119'
# core.telegram.org/resources/cidr.txt (2026-12-21), as netlab.py
TELEGRAM_NETS = ['91.108.56.0/22', '91.108.4.0/22', '91.108.8.0/22', '91.108.16.0/22', '91.108.12.0/22', '149.154.160.0/20',
                 '91.105.192.0/23', '91.108.20.0/22', '185.76.151.0/24']
CONFIGS_RAW = 'https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/'


def netlab(path, body=None, timeout=180):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(NETLAB_URL + path, data=data, method='POST' if data is not None else 'GET')
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.load(r)


def in_telegram(host):
    import ipaddress
    try:
        ip = ipaddress.ip_address(host)
    except (ValueError, TypeError):
        return False
    return any(ip in ipaddress.ip_network(n) for n in TELEGRAM_NETS)


def lab_since(since):
    """The lab's connection records after id `since`, and the id to read from next time."""
    d = netlab('/log?since=%d' % since)
    return d['conns'], d['next'] - 1


def egress_links(codes, per=3):
    """Configs of the given countries from 0xRadikal/Free-v2ray-Configs (Countries/index.json names the files; a config's
    country is the GeoIP country of its server, not of where its traffic leaves: the lab measures that)."""
    idx = json.load(urllib.request.urlopen(CONFIGS_RAW + 'Countries/index.json', timeout=60))
    files = {c['code']: c['file'] for c in idx['countries']}
    out = []
    for code in codes:
        f = files.get(code)
        if not f:
            continue
        text = urllib.request.urlopen(CONFIGS_RAW + urllib.parse.quote(f), timeout=60).read().decode('utf-8', 'replace')
        links = [l.strip() for l in text.splitlines() if '://' in l and not l.strip().startswith('#')][:per]
        out += [{'name': '%s%d' % (code, i + 1), 'link': l, 'country': code} for i, l in enumerate(links)]
    return out, idx.get('generated_at')


def xk_check(links):
    """xray-knife's own verdict on the same links (the pipeline's L3 call): a second opinion when an exit fails."""
    xk = os.environ.get('XRAY_KNIFE')
    if not xk or not links:
        return None
    src, dst = os.path.join(OUT, 'netlab-links.txt'), os.path.join(OUT, 'netlab-xk.csv')
    with open(src, 'w', encoding='utf-8') as f:
        f.write('\n'.join(x['link'] for x in links) + '\n')
    try:
        p = subprocess.run([xk, 'http', '-f', src, '-x', 'csv', '-o', dst, '-t', '16', '-d', '5000', '--timeout', '5000',
                            '-u', 'https://cp.cloudflare.com/generate_204'], stdin=subprocess.DEVNULL,
                           capture_output=True, text=True, timeout=600)
    except subprocess.TimeoutExpired:
        return {'error': 'timeout'}
    import csv
    by_link = {x['link']: x['name'] for x in links}
    rows = []
    if os.path.exists(dst):
        with open(dst, encoding='utf-8', errors='replace') as f:
            for row in csv.DictReader(f):
                link = next((v for k, v in row.items() if 'link' in (k or '').lower()), '') or ''
                out = {k: (v or '')[:90] for k, v in row.items() if 'link' not in (k or '').lower()}
                out['name'] = by_link.get(link.strip(), '?')
                rows.append(out)
    return {'rc': p.returncode, 'rows': rows, 'stderr': (p.stderr or '')[-400:]}


def guest_nc(ip, port=443, wait=8):
    """What the device itself sees for a connection (toybox nc), and how long it took on the host's clock."""
    t0 = time.time()
    out = shell('echo x | timeout %d toybox nc -w %d %s %d 2>&1; echo "rc=$?"' % (wait + 6, wait, ip, port), timeout=wait + 40)
    return {'ms': int((time.time() - t0) * 1000), 'out': ' | '.join(out.strip().splitlines())[-200:]}


def app_via_egress(lc, name, wait=75):
    """The whole emulator through one exit: every connection is reset, and the app reconnects through it."""
    netlab('/profile', {'name': 'via-' + name, 'default': {'action': 'egress', 'egress': name}})
    _, since = lab_since(10 ** 9)
    t = device_ms()
    netlab('/kill', {})
    connected = wait_connected(lc, t, timeout=wait)
    time.sleep(3)
    conns, _ = lab_since(since)
    tg = [c for c in conns if in_telegram(c['host'])]
    return {'connected_ms': (connected - t) if connected else None,
            'tg_conns': len(tg), 'tg_answered': len([c for c in tg if c['down'] > 0]),
            'tg_ends': sorted(set(str(c['end']) for c in tg))[:6], 'other_conns': len(conns) - len(tg)}


def scenario_labcheck(state, lc):
    """The network lab itself, before any test relies on it. (1) The app's own traffic went through it: Telegram's
    datacenters (CONNECT), port 80 (the emulator rewrites HTTP there), DNS. (2) What the device sees for each kind of
    interference (toybox nc to TEST-NET-2 addresses, which the lab answers itself). (3) Each country's exit: where its
    traffic really leaves (Cloudflare's trace), whether Telegram answers through it, GitHub raw; xray-knife's verdict on
    the same configs. (4) The app reconnects through an exit that reaches Telegram."""
    r = {}
    if not NETLAB:
        step('labcheck', ok=False, error='NETLAB is not 1: the emulator is not behind the lab')
        return state
    conns, _ = lab_since(0)
    tg = [c for c in conns if in_telegram(c['host'])]
    r['lab_conns'] = len(conns)
    r['tg_conns'] = len(tg)
    r['tg_ports'] = sorted(set(c['port'] for c in tg))
    r['tg_bytes_down'] = sum(c['down'] for c in tg)
    r['kinds'] = sorted(set((str(c['kind']), c['port'] == 80) for c in conns))  # kind is None for a connection that sent no request
    r['port80'] = [(c['host'], c['kind'], c['end'], c['down']) for c in conns if c['port'] == 80][:12]
    r['github_conns'] = len([c for c in conns if (c.get('sni') or '').endswith('githubusercontent.com')])
    dns = netlab('/dns?since=0')['entries']
    r['dns_queries'] = len(dns)
    r['dns_names'] = sorted(set(e['name'] for e in dns))[:20]
    netlab('/profile', {'name': 'labcheck-semantics', 'rules': [
        {'id': 'refuse', 'hosts': ['198.51.100.1'], 'action': 'refuse'},
        {'id': 'hang', 'hosts': ['198.51.100.2'], 'action': 'hang', 'hang_s': 60},
        {'id': 'blackhole', 'hosts': ['198.51.100.3'], 'action': 'blackhole'}]})
    for name, ip in (('refuse', '198.51.100.1'), ('hang', '198.51.100.2'), ('blackhole', '198.51.100.3')):
        r['guest_' + name] = guest_nc(ip)
    netlab('/profile', {'name': 'pass'})
    codes = [c.strip() for c in os.environ.get('NETLAB_COUNTRIES', 'IR,RU,TR,AE,TM,CN,BY,EG,PK,DE,NL').split(',') if c.strip()]
    links, generated = egress_links(codes)
    r['configs_generated_at'] = generated
    with open(os.path.join(OUT, 'netlab-egress.json'), 'w', encoding='utf-8') as f:
        json.dump(links, f, ensure_ascii=False, indent=1)
    cfg = netlab('/egress', links, timeout=600)
    r['xray_test_rc'] = cfg['test_rc']
    r['xray_test_out'] = cfg['test_out'][-300:]
    r['egress_parse_errors'] = {k: v['error'] for k, v in cfg['egress'].items() if v['error']}
    probe = netlab('/egress/probe', {'github_url': list_url()}, timeout=900)
    table = {}
    for name, p in probe.items():
        body = p['exit'].get('body', '') or ''
        kv = dict(l.split('=', 1) for l in body.splitlines() if '=' in l)
        table[name] = {'exit_ok': p['exit'].get('ok'), 'exit_ip': kv.get('ip'), 'exit_cc': kv.get('loc'),
                       'exit_ms': p['exit'].get('ms'), 'exit_err': p['exit'].get('error'),
                       'tg': {k[3:]: (v['ms'] if v.get('ok') else 'x:' + (v.get('error') or '')[:40]) for k, v in p.items() if k.startswith('tg_')},
                       'github': (p['github']['ms'] if p.get('github', {}).get('ok') else 'x:' + str(p.get('github', {}).get('error') or p.get('github', {}).get('status'))[:60])}
    r['egress'] = table
    xk = xk_check(links)
    if xk:
        r['xray_knife'] = {'rc': xk.get('rc'), 'rows': [{k: v for k, v in row.items() if 'link' not in (k or '').lower()}
                                                      for row in xk.get('rows', [])], 'stderr': xk.get('stderr', '')[-200:]}
    reach = [n for n, t in table.items() if n != 'direct' and t['exit_ok'] and all(isinstance(v, int) for v in t['tg'].values())]
    r['exits_reaching_telegram'] = reach
    if reach:
        r['app_via'] = {reach[0]: app_via_egress(lc, reach[0])}
    blocked = [n for n, t in table.items() if n != 'direct' and t['exit_ok'] and not any(isinstance(v, int) for v in t['tg'].values())]
    r['exits_blocking_telegram'] = blocked
    if blocked:
        r['app_via'] = dict(r.get('app_via', {}), **{blocked[0]: app_via_egress(lc, blocked[0], wait=45)})
    netlab('/profile', {'name': 'pass'})
    t = device_ms()  # before the reset: run 50785312405 reconnected 2 ms after it, before a clock read after it
    netlab('/kill', {})
    r['reconnected_direct_ms'] = (lambda c: c - t if c else None)(wait_connected(lc, t, timeout=60))
    ok = (r['tg_conns'] > 0 and r['tg_bytes_down'] > 0 and r['dns_queries'] > 0 and r['xray_test_rc'] == 0
          and table.get('direct', {}).get('exit_ok') and bool(reach))
    step('labcheck', ok=bool(ok), **r)
    return dump_state(read_prefs()[1], 'labcheck-end')


def list_proxy_hosts(url, state=None):
    """The servers (IPv4 addresses; host names resolved here, every address) of the proxies a list document has, as
    the runner downloads it now: the lab's rules for them must be in place before the app checks them. With the app's
    state, also those its list has from before: the source changes every quarter of an hour, and in run 51052148642 the
    proxy in use was no longer in it, so that it was the only one the lab had not blocked."""
    import socket as _s
    for attempt in range(6):
        try:
            text = urllib.request.urlopen(url, timeout=60).read().decode('utf-8', 'replace')
            break
        except OSError as e:   # GitHub was busy for a moment (503, run 52409107840)
            log('the list again:', e)
            if attempt == 5:
                raise
            time.sleep(10)
    servers = []
    for line in text.splitlines():
        line = line.strip()
        if 'server=' not in line:
            continue
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(line.replace('tg://', 'tg://x/', 1)).query))
        host, port = q.get('server') or q.get('host'), q.get('port')
        if host and port and port.isdigit():
            servers.append((host, int(port)))
    for m in (the_list(state) or {}).get('members', []) if state else ():
        _, host, port = m['id'].split('|')[:3]
        if port.isdigit() and (host, int(port)) not in servers:
            servers.append((host, int(port)))
    ips = set()
    names = {}
    for host, port in servers:
        try:
            infos = _s.getaddrinfo(host, port, _s.AF_INET, _s.SOCK_STREAM)
            addrs = sorted(set(i[4][0] for i in infos))
        except OSError:
            addrs = []
        if host != (addrs[0] if addrs else None):
            names[host] = addrs
        ips.update(addrs)
    # A name may lead the app elsewhere than this machine (a CDN, and secure DNS asks others): in run 52237374724 one proxy was not blocked
    # with all the others for that, and the app rightly went to it. What the app has connected to on a named proxy's port is that proxy's.
    if NETLAB:
        by_port = {}
        for host, port in servers:
            if host in names:
                by_port.setdefault(port, []).append(host)
        for c in lab_since(0)[0]:
            if c.get('port') in by_port and re.match(r'\d+\.\d+\.\d+\.\d+$', str(c.get('host'))) and c['host'] not in ips and not in_telegram(c['host']):
                ips.add(c['host'])
                for host in by_port[c['port']] if len(by_port[c['port']]) == 1 else ():
                    names[host] = names[host] + [c['host']]
    return sorted(ips), servers, names


def app_verdicts(state):
    """The app's own result for each proxy of the url list: available, unavailable (a stored failure) or unchecked."""
    lst = the_list(state) or {}
    prox = state.get('proxies', {})
    out = {}
    for m in lst.get('members', []):
        p = prox.get(m['id']) or {}
        if p.get('lastCheckAt', 0) and p.get('lastOkAt') == p.get('lastCheckAt') and p.get('latency', -1) >= 0:
            out[m['id']] = ('available', p.get('latency'))
        elif p.get('failStreak', 0) > 0:
            out[m['id']] = ('unavailable', None)
        else:
            out[m['id']] = ('unchecked', None)
    return out


def iran_rules(tg_action, proxy_ips, seed, spread):
    """Iran's filtering as OONI measured it (Dec 2026): Telegram's datacenters time out (TCI, most) or are refused
    (Rightel, Irancell); GitHub raw mostly works. Proxies get a spread of the DPI behaviours reported for Iran (net4people,
    MTProxy issue 35): blocked by address (time out, or refused), cut after the first bytes (silence, or a reset),
    throttled, or untouched."""
    return [{'id': 'tg-dc', 'cidr': ['telegram'], 'action': tg_action, 'hang_s': HANG_S},
            {'id': 'proxies', 'hosts': proxy_ips, 'buckets': {'seed': seed, 'spread': spread}}]


# A connection the lab never answers is answered "refused" after this long. The app's own connect timeouts come first,
# so it still sees a time-out; but the emulator keeps a pending proxy connection until then, and with 600 s it held 238
# of them in run 50791394287, when Android's Wi-Fi stopped resolving names and Telegram's own connections stopped.
HANG_S = 20


IRAN_SPREAD = [
    {'weight': 30, 'label': 'works', 'action': 'direct'},
    {'weight': 20, 'label': 'ip-timeout', 'action': 'hang', 'hang_s': 20},
    {'weight': 10, 'label': 'ip-refused', 'action': 'refuse'},
    {'weight': 15, 'label': 'dpi-silence', 'action': 'direct', 'stall_after': 1},
    {'weight': 10, 'label': 'dpi-reset', 'action': 'direct', 'reset_after': 1},
    {'weight': 15, 'label': 'throttled', 'action': 'direct', 'bps': 3000, 'delay_ms': 300}]
WORKING_LABELS = ('works', 'throttled')


def truth_by_endpoint(conns):
    """ip:port -> the lab's bucket label, from the connections it saw (what it really did to each proxy)."""
    out = {}
    for c in conns:
        if c.get('bucket'):
            out['%s:%s' % (c['host'], c['port'])] = c['bucket']
    return out


def confusion(state, truth, names):
    """The app's verdict per proxy against what the lab did: the counts, and every proxy the app got wrong."""
    verdicts = app_verdicts(state)
    table, wrong = {}, []
    for ident, (verdict, ms) in verdicts.items():
        t, server, port = ident.split('|')[:3]
        ips = names.get(server, [server])
        seen = [truth['%s:%s' % (ip, port)] for ip in ips if truth.get('%s:%s' % (ip, port))]
        # A name may have several addresses, and not all of them blocked: the check got one of them (run 51439219063:
        # cdn.turboass.live answered on ...166.87, and a later look went to ...166.119, which the lab had blocked).
        label = next((x for x in seen if (x in WORKING_LABELS) == (verdict == 'available')), seen[0] if seen else 'unseen')
        key = '%s/%s' % (label, verdict)
        table[key] = table.get(key, 0) + 1
        good = label in WORKING_LABELS
        if (verdict == 'available' and not good and label != 'unseen') or (verdict == 'unavailable' and good):
            wrong.append({'proxy': '%s:%s' % (server, port), 'lab': label, 'app': verdict, 'ms': ms})
    return table, wrong


def reinstall_app():
    """A new user: the app's data gone, the same APK again, permissions granted as at setup."""
    adb('uninstall', PKG, timeout=120)
    r = adb('install', '-r', '-g', APK_PATH[0], timeout=300)
    return 'Success' in (r.stdout + r.stderr).decode('utf-8', 'replace')


def wait_checked(fraction=0.97, seconds=300, tag='checks'):
    """Waits until the url list's proxies (that fraction of them) have a check result saved; returns (state, seconds)."""
    t0 = time.time()
    state = {}
    while time.time() - t0 < seconds:
        state = dump_state(read_prefs()[1], tag)
        v = app_verdicts(state)
        if v and sum(1 for x in v.values() if x[0] != 'unchecked') >= fraction * len(v):
            break
        time.sleep(8)
    return state, round(time.time() - t0)


def lab_rate(conns, ips, seconds):
    """Connections per minute the app opened to the given proxy addresses (checks and connection attempts)."""
    n = len([c for c in conns if c['host'] in ips])
    return round(n * 60.0 / max(1, seconds), 1)


def scenario_iranlike(state, lc):
    """A new user in Iran, then a working session under Iran's filtering (OONI's measurements as the model, see
    iran_rules). Every proxy of the list is given one of six behaviours; the app does not know which.
    (1) A fresh install opens while Telegram's datacenters time out: the login screen keeps connecting; its proxy button
    opens Proxy Settings; the list link adds the list (GitHub works). (2) The checks: how long, and the app's verdict
    against what the lab did to each proxy: a proxy it calls Available must really pass traffic. (3) Connect to the
    fastest: Telegram must answer through it. (4) Auto-switch on, then Iran cuts the proxy in use (its new connections
    fall silent after the first bytes): time until the app is on a working proxy. (5) Every proxy blocked for 3 min:
    how hard the app keeps trying (connections per minute), and no crash or ANR. (6) The working ones come back."""
    r = {}
    if not NETLAB:
        step('iranlike', ok=False, error='NETLAB is not 1')
        return state
    variant = os.environ.get('IRAN_VARIANT', 'tci')
    tg_action = 'refuse' if variant == 'rightel' else 'hang'
    ips, servers, names = list_proxy_hosts(list_url(), state)
    r['variant'], r['proxy_ips'], r['host_names'] = variant, len(ips), len(names)
    # The same proxies on a clean network (the run's sweep came first): a proxy that is simply dead is not the app's
    # mistake under filtering.
    baseline = app_verdicts(dump_state(read_prefs()[1], 'ir-baseline'))
    r['baseline_available'] = len([1 for v in baseline.values() if v[0] == 'available'])
    seed = 'iran-%d' % int(time.time() // 86400)
    netlab('/profile', {'name': 'iran-' + variant, 'rules': iran_rules(tg_action, ips, seed, IRAN_SPREAD)})
    netlab('/kill', {})
    _, since0 = lab_since(10 ** 9)
    # (1) a new user
    r['reinstalled'] = reinstall_app()
    t_launch = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    time.sleep(4)
    screenshot('ir-01-launch')
    tap_label('Start Messaging', attempts=5, name='ir-02-intro')
    time.sleep(6)
    screenshot('ir-02-login-connecting')
    r['connected_without_proxy'] = wait_connected(lc, t_launch, timeout=20) is not None
    r['login_texts'] = [x for x in ui_texts(ui_nodes()) if len(x) < 60][:12]
    t_btn = open_proxy_screen()
    r['proxy_button'] = t_btn is not None
    time.sleep(2.5)
    screenshot('ir-03-proxy-settings-empty')
    t_add = device_ms()
    r['list_added'] = add_via_sheet(LIST_LINK, 'ir-add')
    r['add_s'] = round((device_ms() - t_add) / 1000)
    screenshot('ir-04-list-added')
    # (2) the checks, against the lab's truth
    st, r['checks_s'] = wait_checked(fraction=1.0, tag='ir-checked')  # all: 'unchecked' below has to be 0 (run 51548857378 looked at 99)
    conns, since1 = lab_since(since0)
    truth = truth_by_endpoint(conns)
    table, wrong = confusion(st, truth, names)
    r['verdict_vs_lab'] = table
    r['false_available'] = [w for w in wrong if w['app'] == 'available']
    # Unavailable although the lab let it through: only a mistake if it answered on the clean network too.
    clean_ok = set('%s:%s' % (i.split('|')[1], i.split('|')[2]) for i, v in baseline.items() if v[0] == 'available')
    r['false_unavailable'] = [w for w in wrong if w['app'] == 'unavailable' and w['proxy'] in clean_ok]
    r['unavailable_also_on_clean_network'] = len([w for w in wrong if w['app'] == 'unavailable' and w['proxy'] not in clean_ok])
    r['lab_labels'] = {k: list(truth.values()).count(k) for k in set(truth.values())}
    # REVIEW R192: the last blocked ones fail after the last answer; without Telegram connected they waited for ever.
    r['unchecked'] = len([1 for v in app_verdicts(st).values() if v[0] == 'unchecked'])
    r['card_still_checking'] = card_checking()
    screenshot('ir-05-checked')
    # (3) connect to the fastest
    t_fast = device_ms()
    tapped = tap_label('Connect to the fastest', attempts=3)
    r['fastest_tapped'] = tapped is not None
    c = wait_connected(lc, t_fast, timeout=60)
    r['fastest_connected_ms'] = (c - t_fast) if c else None
    cur = current_proxy(read_prefs()[1])
    r['current'] = proxy_key(cur)
    r['current_lab_label'] = truth.get('%s:%s' % (cur.get('ip'), cur.get('port')), 'unseen')
    screenshot('ir-06-connected')
    # (4) Iran cuts the proxy in use
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = set_rotation_timeout_index(0)  # stops the app to write its prefs (run 50791394287: never restarted)
    t_re = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    c = wait_connected(lc, t_re, timeout=60)
    r['restarted_connected_ms'] = (c - t_re) if c else None
    time.sleep(3)
    r['proxy_screen_again'] = ensure_proxy_screen()
    rules = iran_rules(tg_action, ips, seed, IRAN_SPREAD)
    rules.insert(1, {'id': 'cut-current', 'hosts': names.get(cur.get('ip'), [cur.get('ip')]), 'ports': [int(cur.get('port') or 0)],
                     'action': 'direct', 'stall_after': 1})
    netlab('/profile', {'name': 'iran-cut-current', 'rules': rules})
    t_cut = device_ms()
    netlab('/kill', {})
    switched = None
    for _ in range(40):
        time.sleep(3)
        now = current_proxy(read_prefs()[1])
        if proxy_key(now) != r['current']:
            switched = now
            break
    r['switch_s'] = round((device_ms() - t_cut) / 1000) if switched else None
    r['switched_to'] = proxy_key(switched) if switched else None
    r['switched_to_label'] = truth.get('%s:%s' % (switched.get('ip'), switched.get('port')), 'unseen') if switched else None
    c = wait_connected(lc, t_cut, timeout=60) if switched else None
    r['connected_after_switch_ms'] = (c - t_cut) if c else None
    screenshot('ir-07-after-cut')
    # (5) everything blocked for 3 minutes
    netlab('/profile', {'name': 'iran-total', 'rules': [{'id': 'tg-dc', 'cidr': ['telegram'], 'action': tg_action, 'hang_s': HANG_S},
                                                        {'id': 'proxies', 'hosts': ips, 'action': 'hang', 'hang_s': HANG_S}]})
    netlab('/kill', {})
    _, since2 = lab_since(10 ** 9)
    t_total = time.time()
    time.sleep(180)
    conns, _ = lab_since(since2)
    r['total_block_conns_per_min'] = lab_rate(conns, set(ips), time.time() - t_total)
    r['total_block_distinct_proxies'] = len(set(c['host'] for c in conns if c['host'] in set(ips)))
    r['current_during_block'] = proxy_key(current_proxy(read_prefs()[1]))
    r['rows_during_block'] = rows_saying()
    r['card_during_block'] = card_checking()
    screenshot('ir-08-total-block')
    # (6) the working ones come back
    netlab('/profile', {'name': 'iran-' + variant, 'rules': iran_rules(tg_action, ips, seed, IRAN_SPREAD)})
    t_back = device_ms()
    c = wait_connected(lc, t_back, timeout=150)
    r['recovered_ms'] = (c - t_back) if c else None
    r['current_after_recovery'] = proxy_key(current_proxy(read_prefs()[1]))
    screenshot('ir-09-recovered')
    r['anr'] = len(APP_ANRS)
    ok = (r['list_added'] and not r['false_available'] and r['fastest_connected_ms'] is not None
          and r['unchecked'] == 0 and r['card_still_checking'] is None and r['switch_s'] is not None and r['recovered_ms'] is not None)
    # Run 52188672532: the list had been updated two minutes before, and GitHub keeps copies for five: the lab's rules
    # came from one version and the app's proxies from the other. 35 of 100 were in no rule, so nothing was blocked for them.
    r['list_changed'] = sum(n for k, n in table.items() if k.startswith('unseen/')) > 5
    step('iranlike', ok=None if r['list_changed'] else bool(ok), **r)
    netlab('/profile', {'name': 'pass'})
    return dump_state(read_prefs()[1], 'iranlike-end')


LOOK_RX = r'proxy lists: does the network work\? asking '
UNCONFIRMED_RX = r'proxy lists: nothing answers: \d+ failures shown, not stored'


def rows_saying():
    """The statuses of the proxy rows on screen, counted: {'Unavailable': 7, ...}."""
    nodes = ui_nodes()
    out = {}
    for n in visible_rows(nodes):
        said = str(row_status(nodes, n)[0])
        out[said] = out.get(said, 0) + 1
    return out


def ensure_rotation_off():
    for _ in range(3):
        if not rotation_on()[0]:
            return True
        tap_autoswitch(True)
        time.sleep(2)
    return not rotation_on()[0]


NO_PROXY_RX = r'proxy lists: auto-switch round ended: no working proxy'
ROUND_RX = r'proxy lists: auto-switch round \('


def scenario_comeback(state, lc):
    """REVIEW R193, R194: nothing works for a while, and then every proxy works again but the one in use. Telegram's
    state stays "connecting" all the time, so no change of it tells auto-switch to look again. After the sweep (every
    proxy answered a moment ago), Auto-switch on with 5 s, Proxy Settings closed: (1) Telegram's datacenters and every
    proxy hang, for a minute after the first round that found nothing (4 minutes at most): does the app leave the user's
    proxy though nothing answers, and how hard does it try? (2) Every proxy but the one in use works again: seconds until
    the app has switched, and until it is connected (6 minutes at most). (3) The app behind the launcher for 90 s, all
    blocked again: how many checks there?"""
    r = {}
    if not NETLAB:
        step('comeback', ok=False, error='NETLAB is not 1')
        return state
    ips, _, names = list_proxy_hosts(list_url(), state)
    good = best_working(state)
    if not good:
        step('comeback', ok=False, error='no working proxy')
        return state
    connect_good(lc, good[0][2], 'cb-00-good')
    ensure_proxy_screen()
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = set_rotation_timeout_index(0)
    t_re = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    c = wait_connected(lc, t_re, timeout=60)
    r['restarted_connected_ms'] = (c - t_re) if c else None
    time.sleep(12)  # its first reconnects are no drops
    r['proxy_before'] = current_key()
    hang_tg = {'id': 'tg-dc', 'cidr': ['telegram'], 'action': 'hang', 'hang_s': HANG_S}
    # (1)
    netlab('/profile', {'name': 'cb-total', 'rules': [hang_tg, {'id': 'proxies', 'hosts': ips, 'action': 'hang', 'hang_s': HANG_S}]})
    netlab('/kill', {})
    t_block = device_ms()
    _, since = lab_since(10 ** 9)
    hops, last, over = [], r['proxy_before'], None
    while (device_ms() - t_block) / 1000 < 240:
        time.sleep(5)
        k = current_key()
        if k != last:
            hops.append({'s': round((device_ms() - t_block) / 1000), 'to': k})
            last = k
        over = next((t for t, _ in lc.lines_since(t_block, NO_PROXY_RX)), None)
        if over is not None and device_ms() - over > 60_000:
            break
    secs = (device_ms() - t_block) / 1000
    conns, _ = lab_since(since)
    r['hops_while_nothing_answers'] = hops
    r['first_round_over_s'] = round((over - t_block) / 1000) if over else None
    r['blocked_s'] = round(secs)
    r['proxy_conns_per_min'] = lab_rate(conns, set(ips), secs)
    r['checks'] = sched_checks(lc, t_block)
    r['rounds'] = len(lc.lines_since(t_block, ROUND_RX))
    if over is not None:
        r['checks_in_the_minute_after'] = sched_checks(lc, over)
        r['rounds_in_the_minute_after'] = len(lc.lines_since(over, ROUND_RX))
    screenshot('cb-01-nothing-answers')
    # (2)
    used = current_proxy(read_prefs()[1])
    r['proxy_in_use'] = proxy_key(used)
    hosts_used = names.get(used.get('ip'), [used.get('ip')])
    in_use = {'id': 'in-use', 'hosts': hosts_used, 'action': 'hang', 'hang_s': HANG_S}
    netlab('/profile', {'name': 'cb-back', 'rules': [hang_tg, in_use]})
    t_back = device_ms()
    switched = None
    while (device_ms() - t_back) / 1000 < 360:
        time.sleep(3)
        if current_key() != r['proxy_in_use']:
            switched = round((device_ms() - t_back) / 1000)
            break
    r['switched_after_s'] = switched
    c = wait_connected(lc, t_back, timeout=60) if switched is not None else None
    r['connected_after_s'] = round((c - t_back) / 1000) if c else None
    r['rounds_until_then'] = len(lc.lines_since(t_back, ROUND_RX))
    r['checks_until_then'] = sched_checks(lc, t_back)
    r['states'] = [(t - t_back, re.search(STATE_RX, l).group(0)) for t, l in lc.lines_since(t_back, STATE_RX)][:20]
    r['app_log'] = [e for e in app_events(lc, t_back) if not e[1].startswith('check ')][:30]
    screenshot('cb-02-back')
    # (3)
    netlab('/profile', {'name': 'cb-total-2', 'rules': [hang_tg, {'id': 'proxies', 'hosts': ips, 'action': 'hang', 'hang_s': HANG_S}]})
    netlab('/kill', {})
    time.sleep(100)  # a whole round, so that only later looks are left
    shell('input keyevent KEYCODE_HOME')
    time.sleep(12)
    t_bg = device_ms()
    time.sleep(90)
    r['checks_in_background_90s'] = sched_checks(lc, t_bg)
    netlab('/profile', {'name': 'pass'})
    t_fg = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    c = wait_connected(lc, t_fg, timeout=120)
    r['connected_at_the_end_ms'] = (c - t_fg) if c else None
    r['anr'] = len(APP_ANRS)
    r['verdicts'] = {
        'stays_on_the_users_proxy_while_nothing_answers': not hops,
        'on_a_working_proxy_within_120s': switched is not None and switched <= 120 and r['connected_after_s'] is not None,
        'quiet_in_the_background': r['checks_in_background_90s'] <= 12,
    }
    step('comeback', ok=r['anr'] == 0 and all(r['verdicts'].values()), **r)
    return dump_state(read_prefs()[1], 'comeback-end')


NEW_SOURCE = 'https://raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/fast/tg.txt'
EARLY_RX = r'proxy lists: nothing answers: a list is updated before its time'


def moved_state():
    """The app stopped, and its saved state as if the list had been updated 20 minutes ago and its source had other
    proxies since (DumpState --moved); None if that failed."""
    shell(f'am force-stop {PKG}')
    time.sleep(1)
    src = os.path.join(OUT, 'mainconfig-before-moved.xml')
    with open(src, 'wb') as fh:
        fh.write(pull_prefs('mainconfig'))
    part = urllib.parse.urlsplit(list_url()).path.rsplit('/', 1)[1]
    m = subprocess.run(['java', '-cp', DUMP_CP, 'DumpState', '--moved', src, part, NEW_SOURCE, str(20 * 60_000)], capture_output=True, timeout=120)
    if m.returncode != 0 or b'proxy_lists_v1' not in m.stdout:
        log('--moved failed:', m.stderr.decode('utf-8', 'replace')[-300:])
        return None
    return m.stdout


def moved_back():
    """After moved_state(): the list as it was before, so that the scenarios that follow find it (run 50994229058 did not)."""
    shell(f'am force-stop {PKG}')
    time.sleep(1)
    push_prefs('mainconfig', open(os.path.join(OUT, 'mainconfig-before-moved.xml'), 'rb').read())


def push_rotation(user, on):
    """userconfing.xml with Auto-switch on or off, the app stopped."""
    push_prefs('userconfing', re.sub(rb'name="proxyRotationEnabled" value="\w+"', b'name="proxyRotationEnabled" value="%s"' % (b'true' if on else b'false'), user))


def scenario_deadpage(state, lc):
    """REVIEW R195: Telegram is connected through another proxy, and every proxy of a list is blocked while its source has
    others. The user opens the list's page: once all of them have failed twice, the list should be updated, though its
    next update is hours away. 8 minutes at most."""
    r = {}
    if not NETLAB:
        step('deadpage', ok=False, error='NETLAB is not 1')
        return state
    ips, _, _ = list_proxy_hosts(list_url(), state)
    text = urllib.request.urlopen(NEW_SOURCE, timeout=60).read().decode('utf-8', 'replace')
    others = [l.strip() for l in text.splitlines() if re.search(r'server=\d+\.\d+\.\d+\.\d+&', l)]
    others = [l for l in others if re.search(r'server=([\d.]+)&', l).group(1) not in ips]
    title = the_list(state).get('title') or the_list(state).get('providerTitle')
    moved, user = moved_state(), pull_prefs('userconfing')
    if moved is None or not others:
        step('deadpage', ok=False, error='no moved state, or nothing new in ' + NEW_SOURCE)
        return state
    push_prefs('mainconfig', moved)
    push_rotation(user, False)
    t = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    wait_connected(lc, t, timeout=60)
    for link in others[:6]:  # one of the source's new ones, added by hand: it is in no list the app knows
        t = device_ms()
        connect_link(link, 'dp-00-other')
        r['connected_through'] = re.search(r'server=([\d.]+)&', link).group(1)
        time.sleep(3)
        if wait_connected(lc, t, timeout=20) and current_key().startswith(r['connected_through']):
            break
    netlab('/profile', {'name': 'deadpage', 'rules': [{'id': 'old-proxies', 'hosts': ips, 'action': 'hang', 'hang_s': HANG_S}]})
    ensure_proxy_screen()
    t0 = device_ms()
    r['tab'] = title is not None and tap_tab(title) is not None
    updated = None
    while (device_ms() - t0) / 1000 < 480 and updated is None:
        time.sleep(5)
        updated = next((t for t, _ in lc.lines_since(t0 - 20_000, EARLY_RX)), None)
    r['updated_s'] = round((updated - t0) / 1000) if updated else None
    screenshot('dp-01-updated')
    time.sleep(25)
    screenshot('dp-02-after')
    r['texts'] = [x for x in texts_now() if 'proxies' in x or 'online' in x or 'pdated' in x or 'fastest' in x][:8]
    time.sleep(200)  # a page that shows nothing but dead proxies must not ask again and again
    r['updates_in_all'] = len(lc.lines_since(t0 - 20_000, EARLY_RX))
    r['still_connected_through'] = current_key()
    r['checks'] = sched_checks(lc, t0)
    lst = next((l for l in dump_state(read_prefs()[1], 'deadpage').get('lists', []) if l.get('sourceValue') == NEW_SOURCE), None)
    r['proxies_in_the_list'] = len(lst['members']) if lst else None
    r['anr'] = len(APP_ANRS)
    netlab('/profile', {'name': 'pass'})
    step('deadpage', ok=r['anr'] == 0 and updated is not None and r['updates_in_all'] == 1
         and r['still_connected_through'].startswith(r['connected_through']), **r)
    moved_back()
    return dump_state(read_prefs()[1], 'deadpage-end')


def scenario_deadlist(state, lc):
    """REVIEW R195: every proxy of a list has been blocked since its last update, 20 minutes ago, and its source has others
    by now. After the sweep the app is stopped, and its saved state says so: the list's link becomes another list of the
    same repository (DumpState --moved), and the lab blocks every proxy the app knows, and Telegram's datacenters. (1)
    Auto-switch off, as by default: the user opens Proxy Settings. Seconds until the list is updated, until the first new
    proxy has answered, and until one tap on "Connect to the fastest" has the app connected. (2) From the same state,
    Auto-switch on with 5 s and nobody touching the app: seconds until it is connected. Three minutes at most for (1), four
    for (2): without R195 the list's next update is hours away."""
    r = {'parts': []}
    if not NETLAB:
        step('deadlist', ok=False, error='NETLAB is not 1')
        return state
    ips, _, _ = list_proxy_hosts(list_url(), state)
    ips_new, servers_new, _ = list_proxy_hosts(NEW_SOURCE)
    fresh = set(ips_new) - set(ips)
    r['proxies_in_the_app'] = len(the_list(state)['members'])
    r['in_its_source_now'] = len(servers_new)
    r['new_hosts'] = len(fresh)
    good = best_working(state)
    title = the_list(state).get('title') or the_list(state).get('providerTitle')
    if not good or not fresh:
        step('deadlist', ok=False, error='no working proxy, or nothing new in ' + NEW_SOURCE, **r)
        return state
    connect_good(lc, good[0][2], 'dl-00-good')
    ensure_proxy_screen()
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = set_rotation_timeout_index(0)  # stops the app
    moved, user = moved_state(), pull_prefs('userconfing')
    if moved is None:
        step('deadlist', ok=False, error='no moved state', **r)
        return state
    hang_tg = {'id': 'tg-dc', 'cidr': ['telegram'], 'action': 'hang', 'hang_s': HANG_S}
    for name in ('settings', 'autoswitch'):
        one = {'part': name}
        shell(f'am force-stop {PKG}')
        time.sleep(1)
        push_prefs('mainconfig', moved)
        push_rotation(user, name == 'autoswitch')
        netlab('/profile', {'name': 'deadlist-' + name, 'rules': [hang_tg, {'id': 'old-proxies', 'hosts': ips, 'action': 'hang', 'hang_s': HANG_S}]})
        netlab('/kill', {})
        _, since = lab_since(10 ** 9)
        t_app = t0 = device_ms()
        shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
        if name == 'settings':
            ensure_proxy_screen()
            t0 = device_ms()  # the screen is open: what the user waits from
            # The screen opens on the tab of the proxy in use; "Connect to the fastest" is on the list's.
            one['tab'] = title is not None and tap_tab(title) is not None
            time.sleep(8)
            screenshot('dl-settings-01-opened')
        one['proxy_before'] = current_key()
        limit = 180 if name == 'settings' else 240
        first = None
        while (device_ms() - t0) / 1000 < limit:
            time.sleep(2)
            if name == 'settings':
                first = next((t for t, _ in lc.lines_since(t0, r'proxy lists: check [0-9a-f]+ ok, ')), None)
                if first is not None:
                    break
            elif current_key() != one['proxy_before']:
                one['switched_s'] = round((device_ms() - t0) / 1000)
                break
        if name == 'settings':
            one['first_answer_s'] = round((first - t0) / 1000, 1) if first else None
            time.sleep(3)
            screenshot('dl-settings-02-answers')
            t_tap = tap_label('Connect to the fastest', attempts=2)
            c = wait_connected(lc, t_tap, timeout=40) if t_tap is not None else None
            time.sleep(1)
            screenshot('dl-settings-03-connected')
        else:
            c = wait_connected(lc, t0, timeout=60 if one.get('switched_s') is not None else 5)
            screenshot('dl-autoswitch-connected')
        one['connected_s'] = round((c - t0) / 1000, 1) if c else None
        one['proxy_after'] = current_key()
        updated = [round((t - t0) / 1000, 1) for t, _ in lc.lines_since(t_app, EARLY_RX)]  # not t0 - 15 s: in run 51466575621 that was the first part's
        one['updated_before_its_time_s'] = updated
        conns, _ = lab_since(since)
        one['connections_to_the_source'] = sum(1 for x in conns if 'githubusercontent.com' in (x.get('sni') or ''))
        one['checks'] = sched_checks(lc, t0)
        st = dump_state(read_prefs()[1], 'deadlist-' + name)
        lst = next((l for l in st.get('lists', []) if l.get('sourceValue') == NEW_SOURCE), None)
        one['proxies_in_the_list'] = len(lst['members']) if lst else None
        one['list_error'] = (lst.get('lastError'), lst.get('failStreak')) if lst else None
        one['app_log'] = [e for e in app_events(lc, t0) if not e[1].startswith('check ')][:25]
        r['parts'].append(one)
        log('deadlist', json.dumps(one, ensure_ascii=False)[:500])
        netlab('/profile', {'name': 'pass'})
        time.sleep(3)
    r['anr'] = len(APP_ANRS)
    step('deadlist', ok=r['anr'] == 0 and all(o['connected_s'] is not None and len(o['updated_before_its_time_s']) == 1
                                              and o['proxy_after'] != o['proxy_before'] for o in r['parts']), **r)
    moved_back()
    return dump_state(read_prefs()[1], 'deadlist-end')


def scenario_refreshtap(state, lc):
    """REVIEW R196: the user taps Update while the list's own refresh is stuck. After the sweep the list is made 7 hours
    old, so that it is due, GitHub raw sends 60 bytes every 8 s, and the app starts: its refresh spends its minute on that
    connection. New connections are fast again (the user has left the dead spot), and the user taps Update on the card.
    What the app says, and the seconds until the list is updated. Before R196: "An update is already running. Try again in
    a few seconds.", then nothing."""
    r = {}
    if not NETLAB:
        step('refreshtap', ok=False, error='NETLAB is not 1')
        return state
    netlab('/profile', TRICKLE_PROFILE)
    r['aged_by_h'] = 7 if age_list('top100.txt', 7 * 3600 * 1000) else None  # stops the app
    netlab('/kill', {})
    _, since = lab_since(10 ** 9)
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    raw = []
    for _ in range(25):
        time.sleep(1)
        raw = [c for c in lab_since(since)[0] if c.get('rule') == 'github-raw']
        if raw:
            break
    netlab('/profile', {'name': 'pass'})  # for new connections; the refresh's own stays as slow as it was
    ensure_proxy_screen()
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    before = (the_list(dump_state(read_prefs()[1], 'refreshtap-before')) or {}).get('lastUpdatedAt')
    buttons = [n for n in ui_nodes() if (n['text'] or n['desc']).strip() == 'Update']
    r['update_button_enabled'] = [n['enabled'] for n in buttons]
    screenshot('rt-01-before-the-tap')
    d0, t_tap = device_ms(), time.time()
    r['tapped'] = tap_label('Update', attempts=2, exact=True) is not None
    r['said'] = seen_soon(lambda x: 'already running' in x or 'is up to date' in x or 'updated \u00b7 +' in x
                          or 'updated. Proxies' in x or x.startswith("Can't"), 6)
    screenshot('rt-02-after-the-tap')
    updated_s = None
    while time.time() - t_tap < 90 and updated_s is None:
        lst = the_list(dump_state(read_prefs()[1], 'refreshtap')) or {}
        if (lst.get('lastUpdatedAt') or 0) >= d0:
            updated_s = round((lst['lastUpdatedAt'] - d0) / 1000, 1)
        time.sleep(2)
    r['updated_s'] = updated_s
    conns, _ = lab_since(since)
    stuck = next((c for c in conns if raw and c['id'] == raw[0]['id']), None)
    if stuck:
        r['refresh_began_before_the_tap_s'] = round(t_tap - stuck['t0'] / 1000, 1)
        end = stuck.get('client_end_ms')
        r['refresh_ended_after_the_tap_s'] = round((stuck['t0'] + end) / 1000 - t_tap, 1) if end is not None else None
    r['new_connections_to_github'] = [round(c['t0'] / 1000 - t_tap, 1) for c in conns
                                      if 'githubusercontent.com' in (c.get('sni') or '') and (not stuck or c['id'] != stuck['id'])]
    r['card'] = [x for x in texts_now() if 'pdat' in x or 'githubusercontent' in x][:4]
    r['last_updated_before'] = before
    r['anr'] = len(APP_ANRS)
    # The refresh must really have been running at the tap, or the run proves nothing.
    r['refresh_ran_at_the_tap'] = bool(stuck) and (r['refresh_ended_after_the_tap_s'] is None or r['refresh_ended_after_the_tap_s'] > -0.5)
    step('refreshtap', ok=r['anr'] == 0 and r['refresh_ran_at_the_tap'] and r['tapped'] and updated_s is not None
         and updated_s <= 20 and 'already running' not in (r['said'] or ''), **r)
    return dump_state(read_prefs()[1], 'refreshtap-end')


FASTEST_RX = re.compile(r'^(Connect|Connecting|Connected) to the fastest')


def fastest_row():
    """The row "Connect to the fastest" of a list's tab: (its title, its value, its node), or None if it is not on screen."""
    for n in ui_nodes():
        t = n['desc'] or n['text']
        if FASTEST_RX.match(t):
            title, _, value = t.partition('\n')
            return title, value, n
    return None


def scenario_fastdead(state, lc):
    """REVIEW R200: the proxy in use is its list's fastest, and dies. What does "Connect to the fastest" do, the way out of
    one tap? Auto-switch is off, as by default, and all results are minutes old, so for a quarter of an hour nothing is checked
    again by itself. Each round, the row's proxy is connected and left alone for 45 s; then the open connections to it get
    nothing more, and new ones hang, or are accepted and never answered (as behind a filter). "elsewhere": the user notices it on
    another screen, and opens the list's tab 30 s later; "watching": the tab is open all along. The row is read every few
    seconds: seconds until it offers another proxy, and until a tap on it has the app connected. After 100 s it is tapped
    whatever it says, as a user would. In the last round the next proxy dies too, 13 s after it was chosen (it has answered
    its check by then, and its connection has not held for 30 s yet): seconds until the app has noticed, and until a tap has
    it connected again."""
    r = {'rounds': []}
    if not NETLAB:
        step('fastdead', ok=False, error='NETLAB is not 1')
        return state
    _, _, names = list_proxy_hosts(list_url(), state)
    title = the_list(state).get('title') or the_list(state).get('providerTitle')
    ids = {key_of_identity(k): k for k in state.get('proxies', {}) if k.startswith('mtproto|')}

    def hosts_of(used):
        return names.get(used.get('ip')) or [used.get('ip')]

    def failed_s(used, since):
        """Seconds until a check of that proxy has failed, by the app's log."""
        k = ids.get(proxy_key(used))
        t = next((t for t, _ in lc.lines_since(since, 'check %s failed' % check_tag(k))), None) if k else None
        return round((t - since) / 1000, 1) if t else None

    ensure_proxy_screen()
    r['rotation_off'] = ensure_rotation_off()
    for i, (where, action) in enumerate((('elsewhere', 'hang'), ('elsewhere', 'blackhole'), ('watching', 'hang'))):
        if i:
            time.sleep(35)  # the last round's trouble is over once a connection has held for 30 s
        one = {'where': where, 'action': action}
        tag = 'fd-%d-%s-%s' % (i + 1, where, action)
        ensure_proxy_screen()
        tap_tab(title)
        page_to_top()
        row = fastest_row()
        one['row_at_first'] = row[:2] if row else None
        if row and not row[0].startswith('Connected'):
            t = tap_timed(row[2])
            c = wait_connected(lc, t, 40)
            one['first_connect_s'] = round((c - t) / 1000, 1) if c else None
            time.sleep(2)
            row = fastest_row()
            one['row_connected'] = row[:2] if row else None
        if where == 'elsewhere':
            shell('input keyevent KEYCODE_BACK')
        time.sleep(45)  # settled: the connection has held
        used = current_proxy(read_prefs()[1])
        one['proxy'] = proxy_key(used)
        hosts_used = hosts_of(used)
        rule = {'id': 'in-use', 'hosts': hosts_used, 'action': action}
        netlab('/profile', {'name': 'fastdead-%d' % (i + 1), 'rules': [dict(rule, hang_s=HANG_S) if action == 'hang' else rule]})
        cut = device_ms()
        one['frozen'] = sum(netlab('/freeze?host=' + h, {}).get('frozen', 0) for h in hosts_used)
        t0 = cut
        if where == 'elsewhere':
            time.sleep(30)
            one['on_the_proxy_screen'] = ensure_proxy_screen()
            tap_tab(title)
            t0 = device_ms()  # the row is in front of the user
        seen, offers, last = [], None, None
        while (device_ms() - t0) / 1000 < 100:
            row = fastest_row()
            now = device_ms()
            if row:
                last = row
                if not seen or tuple(seen[-1][1:]) != row[:2]:
                    seen.append((round((now - t0) / 1000, 1),) + row[:2])
                    screenshot('%s-row-%d' % (tag, len(seen)))
                if row[0].startswith('Connect to'):
                    offers = now
                    break
            time.sleep(1)
        one['row'] = seen
        one['offers_another_s'] = round((offers - t0) / 1000, 1) if offers else None
        t_tap = tap_timed(last[2]) if last else None
        c = wait_connected(lc, t_tap, 40) if t_tap else None
        time.sleep(2)
        row = fastest_row()
        one['row_after_the_tap'] = row[:2] if row else None
        screenshot(tag + '-tapped')
        one['proxy_changed'] = current_key() != one['proxy']
        one['connected_s'] = round((c - t0) / 1000, 1) if c and one['proxy_changed'] else None
        one['failed_s'] = failed_s(used, cut)
        one['states_since_the_cut'] = [(t - cut, re.search(STATE_RX, l).group(0)) for t, l in lc.lines_since(cut, STATE_RX)][:16]
        one['app_log'] = [(t - (t0 - cut), x) for t, x in app_events(lc, cut)][:40]
        if where == 'watching' and one['connected_s'] is not None:
            time.sleep(max(0, 13 - (device_ms() - t_tap) / 1000))
            used2 = current_proxy(read_prefs()[1])
            nxt = {'proxy': proxy_key(used2), 'row': []}
            netlab('/profile', {'name': 'fastdead-next', 'rules': [dict(rule, hosts=hosts_used + hosts_of(used2), hang_s=HANG_S)]})
            cut2 = device_ms()
            nxt['frozen'] = sum(netlab('/freeze?host=' + h, {}).get('frozen', 0) for h in hosts_of(used2))
            while (device_ms() - cut2) / 1000 < 120 and nxt.get('failed_s') is None:
                row = fastest_row()
                if row and (not nxt['row'] or tuple(nxt['row'][-1][1:]) != row[:2]):
                    nxt['row'].append((round((device_ms() - cut2) / 1000, 1),) + row[:2])
                time.sleep(1)
                nxt['failed_s'] = failed_s(used2, cut2)
            time.sleep(1.5)
            row = fastest_row()
            nxt['row'].append((round((device_ms() - cut2) / 1000, 1),) + (row[:2] if row else ()))
            screenshot(tag + '-next-row')
            t_tap = tap_timed(row[2]) if row else None
            c = wait_connected(lc, t_tap, 40) if t_tap else None
            time.sleep(1)
            screenshot(tag + '-next-tapped')
            nxt['proxy_changed'] = current_key() != nxt['proxy']
            nxt['connected_s'] = round((c - cut2) / 1000, 1) if c and nxt['proxy_changed'] else None
            nxt['app_log'] = app_events(lc, cut2)[:30]
            one['next'] = nxt
        r['rounds'].append(one)
        log('fastdead', json.dumps(one, ensure_ascii=False)[:900])
        netlab('/profile', {'name': 'pass'})
        time.sleep(5)
    r['anr'] = len(APP_ANRS)
    step('fastdead', ok=r['anr'] == 0 and all(o['frozen'] > 0 and o['offers_another_s'] is not None and o['connected_s'] is not None
                                              and (o['where'] != 'watching' or (o['next'].get('failed_s') or 999) <= 60
                                                   and o['next']['connected_s'] is not None) for o in r['rounds']), **r)
    return dump_state(read_prefs()[1], 'fastdead-end')


def scenario_otherlist(state, lc):
    """REVIEW R201, R202: the user has more than one list, and only one is in trouble. (1) Its host is throttled (GitHub
    raw, 60 bytes every 8 s). The user taps Update on it, then opens a list link from a fast host (jsDelivr): seconds until
    that link's sheet has its list. (2) Every proxy of the list is blocked: the open connections get nothing more, new ones
    hang. My Proxies has one that works (a relay on the runner in front of a proxy the lab does not touch), the proxy in use
    is only in the list, Auto-switch is on with its 10 s, and nobody touches the app: seconds until it is connected again."""
    r = {}
    if not NETLAB:
        step('otherlist', ok=False, error='NETLAB is not 1')
        return state
    title = the_list(state).get('title') or the_list(state).get('providerTitle')
    # (1)
    netlab('/profile', TRICKLE_PROFILE)
    netlab('/kill', {})
    time.sleep(3)
    ensure_proxy_screen()
    tap_tab_scrolling(title)
    page_to_top()
    _, since = lab_since(10 ** 9)
    r['update_tapped'] = tap_label('Update', attempts=2, exact=True) is not None
    time.sleep(5)
    d1, t1, said = device_ms(), time.time(), None
    view('tg://proxy?list=' + rfc3986_encode(JSD_PERF1) + '&name=' + rfc3986_encode('Another host'))
    while time.time() - t1 < 200 and said is None:
        time.sleep(1.5)
        hit = sheet_said(texts_now())
        if hit:
            said = (round(time.time() - t1, 1), hit)
    r['sheet_said'] = said
    r['failed_downloads'] = failed_downloads(lc, d1)
    r['the_update_still_ran'] = any(c.get('rule') == 'github-raw' and not c.get('end') for c in lab_since(since)[0])
    screenshot('ol-01-the-sheet')
    shell('input keyevent KEYCODE_BACK')
    time.sleep(2)
    netlab('/profile', {'name': 'pass'})
    netlab('/kill', {})
    ensure_proxy_screen()
    r['update_ended_s'] = wait_not_updating(150)[0]
    # (2)
    good = best_working(state)
    _, server, port, _, _, secret = good[0][2].split('|')
    relay = DelayRelay(server, port, listen_port=7075)
    r['relay_to'] = f'{server}:{port}'
    t = connect_link(f'tg://proxy?server=10.0.2.2&port={relay.port}&secret={secret}', 'ol-02-relay')
    r['relay_connected'] = bool(t and wait_connected(lc, t, 45))
    ensure_proxy_screen()
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = rotation_on()[1]
    st = dump_state(read_prefs()[1], 'otherlist-relay')
    mine = {m['id'] for l in st.get('lists', []) if l.get('id') == 'my' for m in l['members']}
    r['my_proxies'] = [i.split('|')[1] for i in mine]
    tap_tab_scrolling(title)
    page_to_top()
    for _, _, i in [g for g in best_working(st) if g[2] not in mine][:6]:
        n = next((x for x in ui_nodes() if (x['text'] or '').strip() == ':'.join(i.split('|')[1:3])), None)
        if n is not None:
            t = tap_timed(n)
            if wait_connected(lc, t, 40) and current_key() == key_of_identity(i):
                r['in_use'] = i.split('|')[1]
                break
    time.sleep(40)  # its connection has held
    key = current_key()
    ips, _, names = list_proxy_hosts(list_url(), st)
    netlab('/profile', {'name': 'otherlist', 'rules': [{'id': 'the-list', 'hosts': ips, 'action': 'hang', 'hang_s': HANG_S}]})
    cut = device_ms()
    host = current_proxy(read_prefs()[1]).get('ip')
    r['frozen'] = sum(netlab('/freeze?host=' + h, {}).get('frozen', 0) for h in names.get(host) or [host])
    ms, now = wait_switch(key, cut, 240)
    # Its connection may be up before the new proxy is seen in the app's settings: 15 ms after the switch in run 51059298022.
    sw = next((t for t, x in app_events(lc, cut) if 'switching to' in x), None) if ms else None
    c = wait_connected(lc, cut + sw, 40) if sw is not None else None
    r['switched_after_s'] = round(sw / 1000, 1) if sw is not None else None
    r['connected_after_s'] = round((c - cut) / 1000, 1) if c else None
    r['proxy_after'] = (now or {}).get('ip')
    r['checks'] = sched_checks(lc, cut)
    events = app_events(lc, cut)
    r['dropped_after_s'] = next((round(t / 1000, 1) for t, x in events if x.startswith('connection to the proxy dropped')), None)
    r['app_log'] = [e for e in events if not e[1].startswith('check ')][:30]
    screenshot('ol-03-after-the-switch')
    netlab('/profile', {'name': 'pass'})
    r['anr'] = len(APP_ANRS)
    step('otherlist', ok=r['anr'] == 0 and said is not None and said[0] <= 15 and 'proxies' in said[1]
         and r['connected_after_s'] is not None and r['proxy_after'] == '10.0.2.2'
         and r['connected_after_s'] - (r['dropped_after_s'] or 0) <= 60, **r)
    return dump_state(read_prefs()[1], 'otherlist-end')


def aged_state(ms):
    """The app stopped, and its saved state with every check's result `ms` older (DumpState --checks); None if that failed."""
    shell(f'am force-stop {PKG}')
    time.sleep(1)
    src = os.path.join(OUT, 'mainconfig-before-checks.xml')
    with open(src, 'wb') as fh:
        fh.write(pull_prefs('mainconfig'))
    m = subprocess.run(['java', '-cp', DUMP_CP, 'DumpState', '--checks', src, str(ms)], capture_output=True, timeout=120)
    if m.returncode != 0 or b'proxy_lists_v1' not in m.stdout:
        log('--checks failed:', m.stderr.decode('utf-8', 'replace')[-300:])
        return None
    return m.stdout


def first_results(lc, since):
    """{tag: ms after since of its first result}, and the tags in the order their checks started."""
    results = {}
    for t, line in lc.lines_since(since, r'proxy lists: check [0-9a-f]+ (ok|failed)'):
        results.setdefault(re.search(r'check ([0-9a-f]+) ', line).group(1), t - since)
    started = []
    for t, line in lc.lines_since(since, SCHED_RX):
        tag = re.search(r'check ([0-9a-f]+) started', line).group(1)
        if tag not in started:
            started.append(tag)
    return results, started


def scenario_front(state, lc):
    """REVIEW R203, R204, R205: in which order are the proxies checked? Two lists: the lab blocks every proxy of the first,
    those that only the second has work. Every result is 20 minutes old (DumpState --checks), so the screen asks them all
    again; Telegram is connected through one of the second list. (1) The screen opens on the second list: seconds until the
    rows on screen have their results, and until all of that list has; how many of the first 40 checks are its own. Then Test
    All, while the dead ones are still being checked: seconds until the rows on screen have new results. (2) From
    the same state, on the first list's tab: the user flings to its end. Seconds from there until the rows on screen are
    asked (before R204: behind all that had passed by)."""
    r = {}
    if not NETLAB:
        step('front', ok=False, error='NETLAB is not 1')
        return state
    first = the_list(state)
    title = first.get('title') or first.get('providerTitle')
    r['second_added'] = add_via_sheet('tg://proxy?list=' + rfc3986_encode(NEW_SOURCE) + '&name=Second', 'fr-00-second')
    wait_not_updating(60)
    time.sleep(45)  # its new proxies are checked
    st = dump_state(read_prefs()[1], 'front-both')
    second = next((l for l in st.get('lists', []) if l.get('sourceValue') == NEW_SOURCE), None)
    if second is None:
        step('front', ok=False, error='the second list is not there', **r)
        return st
    ips, _, _ = list_proxy_hosts(list_url(), st)
    blocked = {m['id'] for m in first['members']}
    own = [m['id'] for m in second['members'] if m['id'] not in blocked and m['id'].split('|')[1] not in ips]
    r['first'], r['second'], r['only_in_the_second'] = len(first['members']), len(second['members']), len(own)
    prox = st.get('proxies', {})
    good = sorted((prox[i]['latency'], i) for i in own if prox.get(i, {}).get('lastOkAt') and prox[i]['lastOkAt'] == prox[i]['lastCheckAt'])
    r['of_those_answered'] = len(good)
    ensure_proxy_screen()
    ensure_rotation_off()
    tap_tab_scrolling('Second')
    page_to_top()
    # The fastest rows are mostly proxies that both lists have (run 51435999977): look further down for one that only the
    # second has.
    of_addr = {addr_of_identity(i): i for _, i in good}
    tried = set()
    for _ in range(8):
        n = next((x for x in visible_rows() if x['text'].strip() in of_addr and x['text'].strip() not in tried), None)
        if n is None:
            swipe_up()
            continue
        addr = n['text'].strip()
        tried.add(addr)
        t = tap_timed(n)
        if wait_connected(lc, t, 40) and current_key() == key_of_identity(of_addr[addr]):
            r['in_use'] = of_addr[addr].split('|')[1]
            break
    screenshot('fr-00-in-use')
    if 'in_use' not in r:
        step('front', ok=False, error='no proxy of the second list in use', tried=len(tried), **r)
        return st
    aged = aged_state(20 * 60_000)
    if aged is None:
        step('front', ok=False, error='no aged state', **r)
        return st
    netlab('/profile', {'name': 'front', 'rules': [{'id': 'the-first', 'hosts': ips, 'action': 'hang', 'hang_s': HANG_S}]})
    tags = {check_tag(m['id']): m['id'] for m in second['members']}
    own_tags = {check_tag(i) for i in own}
    by_addr = {addr_of_identity(m['id']): check_tag(m['id']) for l in (first, second) for m in l['members']}

    def start_again():
        shell(f'am force-stop {PKG}')
        time.sleep(1)
        push_prefs('mainconfig', aged)
        t = device_ms()
        shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
        up = wait_connected(lc, t, 60)
        tap_label('Start Messaging', attempts=1)
        time.sleep(35)  # it has held: nothing here is about the proxy in use
        return up is not None

    # (1)
    r['connected_again'] = start_again()
    opened = open_proxy_screen()
    time.sleep(3)
    nodes = ui_nodes()
    r['tab_in_front'] = selected_tab(nodes)
    rows = [n['text'].strip() for n in visible_rows(nodes)]
    screenshot('fr-01-second')
    for _ in range(40):
        time.sleep(5)
        results, started = first_results(lc, opened)
        if len(own_tags & set(results)) >= len(own_tags) and all(by_addr.get(a) in results for a in rows):
            break
    r['rows'] = rows
    r['rows_done_s'] = round(max(results.get(by_addr.get(a), 10 ** 6) for a in rows) / 1000, 1) if rows else None
    own_rows = [results.get(by_addr.get(a), 10 ** 6) for a in rows if by_addr.get(a) in own_tags]
    r['own_rows_done_s'] = round(max(own_rows) / 1000, 1) if own_rows else None  # those that work: a dead one takes 10 s
    of_own = sorted(results[x] for x in own_tags if x in results)
    r['own_done_s'] = round(of_own[-1] / 1000, 1) if len(of_own) == len(own_tags) else None
    r['nine_tenths_of_own_done_s'] = round(of_own[len(own_tags) * 9 // 10] / 1000, 1) if len(of_own) > len(own_tags) * 9 // 10 else None
    r['first_40_checks_of_the_second'] = len([x for x in started[:40] if x in tags])
    screenshot('fr-02-second-done')
    # Test All, while the dead ones are still being checked: the rows on screen go first (R204).
    page_to_top()
    rows = row_titles()[0]
    t = tap_label('Test All', attempts=2, exact=True)
    r['test_all_rows'] = rows if t is not None else None
    if t is not None:
        for _ in range(40):
            time.sleep(4)
            results, _ = first_results(lc, t)
            if all(by_addr.get(a) in results for a in rows):
                break
        r['test_all_rows_done_s'] = round(max(results.get(by_addr.get(a), 10 ** 6) for a in rows) / 1000, 1) if rows else None
        screenshot('fr-02b-test-all')
    shell('input keyevent KEYCODE_BACK')
    # (2)
    start_again()
    opened = open_proxy_screen()
    time.sleep(1.5)
    tap_tab_scrolling(title)
    page_to_end(12)
    there = device_ms()
    rows = row_titles()[0]
    screenshot('fr-03-the-end')
    for _ in range(40):
        time.sleep(4)
        results, started = first_results(lc, opened)
        if all(by_addr.get(a) in results for a in rows):
            break
    asked = {}
    for t, line in lc.lines_since(opened, SCHED_RX):
        asked.setdefault(re.search(r'check ([0-9a-f]+) started', line).group(1), t)
    waits = [round((asked[by_addr[a]] - there) / 1000, 1) if by_addr.get(a) in asked else None for a in rows]
    r['rows_at_the_end'], r['asked_after_s'] = rows, waits
    screenshot('fr-04-the-end-done')
    netlab('/profile', {'name': 'pass'})
    r['anr'] = len(APP_ANRS)
    # The second list also has proxies of the first, blocked ones that had answered as well: no order can tell them apart
    # (run 51440605549: 77 of them, eight at a time for 10 s each: 93 s). Rows on screen wait for none of them (R206, R208).
    shared = r['second'] - r['only_in_the_second']
    r['own_limit_s'] = round(shared * 10 / 8 + 20)
    step('front', ok=r['anr'] == 0 and bool(rows) and (r['own_rows_done_s'] or 999) <= 3 and (r['rows_done_s'] or 999) <= 15
         and (r['nine_tenths_of_own_done_s'] or 999) <= r['own_limit_s']
         and (r.get('test_all_rows_done_s') or 999) <= 15 and all(w is not None and w <= 15 for w in waits), **r)
    return dump_state(read_prefs()[1], 'front-end')


def app_pid():
    return shell(f'pidof {PKG}').strip().split(' ')[0]


def back_to_app():
    """As a tap on the launcher's icon does it: the task comes to the front as it was left."""
    t = device_ms()
    shell(f'am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {PKG}/{ACTIVITY}', timeout=90)
    return t


def scenario_longaway(state, lc):
    """REVIEW R200: a list's tab is in front, the app is left for 16 minutes, and comes back. By then every result is older
    than the 15 minutes the screens reuse them for, and nobody touches anything. Which checks start, when, and after what:
    the return itself, or a change of Telegram's connection state that happened to come? The rows on screen should be asked
    first, then the rest. A second return a minute later should ask only for what failed."""
    r = {}
    title = the_list(state).get('title') or the_list(state).get('providerTitle')
    ensure_proxy_screen()
    r['rotation_off'] = ensure_rotation_off()
    tap_tab(title)
    page_to_top()
    time.sleep(20)  # what runs ends, and the rows sort
    r['rows'] = row_titles()[0]
    screenshot('la-00-before')
    pid, left = app_pid(), device_ms()
    shell('input keyevent KEYCODE_HOME')
    time.sleep(16 * 60)
    r['checks_while_away'] = sched_checks(lc, left)
    before = dump_state(read_prefs()[1], 'longaway-left')
    back = back_to_app()
    screenshot('la-01-back')
    r['process_kept'] = app_pid() == pid
    for i, s in enumerate((3, 10, 30, 75)):
        time.sleep(max(0, s - (device_ms() - back) / 1000))
        if i == 0:
            r['rows_after_3s'] = row_titles()[0]
        r['card_%ds' % s] = card_checking()
        screenshot('la-02-%ds' % s)
    starts = [t - back for t, _ in lc.lines_since(back, SCHED_RX)]
    r['first_check_ms'] = starts[0] if starts else None
    r['checks_after'] = {str(s): len([x for x in starts if x <= s * 1000]) for s in (3, 10, 75)}
    r['states'] = [(t - back, re.search(STATE_RX, l).group(0)) for t, l in lc.lines_since(back, STATE_RX)][:12]
    r['app_log'] = app_events(lc, back)[:30]
    r['proxies'] = len(the_list(before).get('members') or []) or None
    after = dump_state(read_prefs()[1], 'longaway-back')
    shell('input keyevent KEYCODE_HOME')
    time.sleep(20)
    again = back_to_app()
    time.sleep(20)
    r['checks_on_the_second_return'] = sched_checks(lc, again)
    screenshot('la-03-second-return')
    r['anr'] = len(APP_ANRS)
    step('longaway', ok=r['anr'] == 0 and r['process_kept'] and r['checks_while_away'] <= 8 and bool(starts) and starts[0] <= 4000
         and r['checks_after']['75'] >= 90, **r)
    return after


def scenario_vanish(state, lc):
    """The connection in use dies without a word: nothing passes on it any more, but nothing ends it either. After the
    sweep, Auto-switch on with 5 s. Three times: the proxy is gone altogether (its server lost power: new connections to
    it get no answer), first with the app on the login screen, then with Proxy Settings open; and then only the open
    connections are dead and the proxy works (a middlebox forgot the flow). Seconds until Telegram tries a new
    connection, until its state says so, until the app is on another proxy, and until it is connected. The proxy that
    works should be kept."""
    r = {'rounds': []}
    if not NETLAB:
        step('vanish', ok=False, error='NETLAB is not 1')
        return state
    _, _, names = list_proxy_hosts(list_url(), state)
    good = best_working(state)
    if not good:
        step('vanish', ok=False, error='no working proxy')
        return state
    connect_good(lc, good[0][2], 'va-00-good')
    ensure_proxy_screen()
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = set_rotation_timeout_index(0)
    for where, gone in (('login', True), ('settings', True), ('login', False)):
        one = {'where': where, 'proxy_gone': gone}
        shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
        if where == 'settings':
            ensure_proxy_screen()
        time.sleep(45)  # settled: its first reconnects are over, and the connection has held
        used = current_proxy(read_prefs()[1])
        one['proxy'] = proxy_key(used)
        hosts_used = names.get(used.get('ip')) or [used.get('ip')]
        if gone:
            netlab('/profile', {'name': 'vanish-' + where, 'rules': [{'id': 'in-use', 'hosts': hosts_used, 'action': 'hang', 'hang_s': HANG_S}]})
        _, since = lab_since(10 ** 9)
        t0, lab_t0 = device_ms(), time.time() * 1000
        one['frozen'] = sum(netlab('/freeze?host=' + h, {}).get('frozen', 0) for h in hosts_used)
        while (device_ms() - t0) / 1000 < (240 if gone else 120):
            time.sleep(2)
            if current_key() != one['proxy']:
                one['switched_s'] = round((device_ms() - t0) / 1000)
                break
        c = wait_connected(lc, t0, timeout=60)
        one['connected_s'] = round((c - t0) / 1000, 1) if c else None
        conns, _ = lab_since(since)
        tries = [x['t0'] - lab_t0 for x in conns if x['host'] in hosts_used and x['t0'] >= lab_t0]
        one['first_new_connection_s'] = round(tries[0] / 1000, 1) if tries else None
        one['states'] = [(t - t0, re.search(STATE_RX, l).group(0)) for t, l in lc.lines_since(t0, STATE_RX)][:12]
        one['app_log'] = [e for e in app_events(lc, t0) if not e[1].startswith('check ')][:12]
        screenshot('va-%s-%s' % (where, 'gone' if gone else 'flow'))
        r['rounds'].append(one)
        netlab('/profile', {'name': 'pass'})
        time.sleep(5)
    r['anr'] = len(APP_ANRS)
    step('vanish', ok=r['anr'] == 0 and all(o['frozen'] > 0 and o['connected_s'] is not None
                                            and (o.get('switched_s') is not None) == o['proxy_gone'] for o in r['rounds']), **r)
    return dump_state(read_prefs()[1], 'vanish-end')


def scenario_blackout(state, lc):
    """REVIEW R192: "Checking…" must end when nothing answers, and the list must come right by itself afterwards. After
    the sweep, with Auto-switch off and the list's tab open, every connection hangs. (1) Test All: when does the card
    stop saying "Checking…", what do the rows say then, and is a failure stored for proxies that worked a minute ago?
    (2) Three minutes more: how often does the app look for the network? (3) Check Now on a row: when does it have its
    answer? (4) The proxies work again, while Telegram's datacenters and the proxy in use stay blocked: Telegram cannot
    connect, so only the app's own look can tell. When is the list right again?"""
    r = {}
    if not NETLAB:
        step('blackout', ok=False, error='NETLAB is not 1')
        return state
    label = 'Raydikalx Top 100'
    clean_ok = [i for i, v in app_verdicts(dump_state(read_prefs()[1], 'bo-clean')).items() if v[0] == 'available']
    r['clean_available'] = len(clean_ok)
    ips, _, names = list_proxy_hosts(list_url(), state)
    ensure_proxy_screen()
    tap_tab('My Proxies')
    page_to_top()
    r['rotation_off'] = ensure_rotation_off()
    tap_tab_scrolling(label)
    netlab('/profile', {'name': 'blackout', 'default': {'action': 'hang', 'hang_s': HANG_S}})
    netlab('/kill', {})
    # (1)
    tapped, t0 = None, 0
    for _ in range(7):
        page_to_top()
        t0 = device_ms()
        tapped = tap_label('Test All', attempts=1, exact=True)
        if tapped is not None:
            break
    r['test_all_tapped'] = tapped is not None
    seen, ended, last = False, None, None
    while (device_ms() - t0) / 1000 < 420:
        time.sleep(4)
        now = card_checking()
        if now is not None:
            seen, last = True, now
        elif seen:
            time.sleep(3)
            if card_checking() is None:
                ended = round((device_ms() - t0) / 1000)
                break
    r['card_said_checking'], r['last_checking'], r['checking_ended_s'] = seen, last, ended
    time.sleep(2)
    r['card_then'] = [x for x in texts_now() if len(x) < 60][:14]
    r['rows_then'] = rows_saying()
    screenshot('bo-01-nothing-answers')
    st = dump_state(read_prefs()[1], 'bo-blackout')
    now = app_verdicts(st)
    r['stored_as_failed'] = len([i for i in clean_ok if now.get(i, ('gone',))[0] == 'unavailable'])
    # (2)
    _, since = lab_since(10 ** 9)
    t_quiet = device_ms()
    time.sleep(180)
    conns, _ = lab_since(since)
    secs = (device_ms() - t_quiet) / 1000
    r['looks_in_3_min'] = len(lc.lines_since(t_quiet, LOOK_RX))
    r['checks_in_3_min'] = sched_checks(lc, t_quiet)
    r['proxy_conns_per_min'] = lab_rate(conns, set(ips), secs)
    r['card_after_3_min'] = card_checking()
    r['rows_after_3_min'] = rows_saying()
    # (3)
    row = next(iter(visible_rows()), None)
    if row is None:
        swipe_up_small()
        time.sleep(1)
        row = next(iter(visible_rows()), None)
    if row is not None:
        long_press(row)
        t_now = device_ms()
        r['check_now_tapped'] = tap_label('Check Now', attempts=2, exact=True) is not None
        hit = wait_log(lc, UNCONFIRMED_RX, t_now, 60)
        r['check_now_answer_s'] = round((hit[0] - t_now) / 1000) if hit else None
        time.sleep(0.6)
        screenshot('bo-02-check-now')
    # (4)
    cur = current_proxy(read_prefs()[1])
    hosts_cur = names.get(cur.get('ip'), [cur.get('ip')])
    netlab('/profile', {'name': 'proxies-back', 'rules': [
        {'id': 'tg-dc', 'cidr': ['telegram'], 'action': 'hang', 'hang_s': HANG_S},
        {'id': 'in-use', 'hosts': hosts_cur, 'action': 'hang', 'hang_s': HANG_S}]})
    t_back = device_ms()
    back, available = None, 0
    while (device_ms() - t_back) / 1000 < 240:
        time.sleep(5)
        st = dump_state(read_prefs()[1], 'bo-back')
        prox = st.get('proxies', {})
        available = len([i for i in clean_ok if prox.get(i, {}).get('lastOkAt', 0) >= t_back])
        if available >= 0.9 * len(clean_ok):
            back = round((device_ms() - t_back) / 1000)
            break
    first = next(iter(lc.lines_since(t_back, r'proxy lists: check [0-9a-f]+ started')), None)
    r['second_tries_start_s'] = round((first[0] - t_back) / 1000) if first else None
    r['available_again'], r['available_again_s'] = available, back
    r['connected_meanwhile'] = any(x.endswith('-> 3') for x in state_changes(lc, t_back))
    time.sleep(4)
    r['rows_at_the_end'] = rows_saying()
    screenshot('bo-03-back')
    netlab('/profile', {'name': 'pass'})
    netlab('/kill', {})
    t = device_ms()
    r['reconnected_ms'] = (lambda c: c - t if c else None)(wait_connected(lc, t, timeout=90))
    r['anr'] = len(APP_ANRS)
    r['checks'] = {
        'checking_ends': ended is not None and ended <= 260 and not r['rows_then'].get('Checking...'),
        'nothing_stored': r['stored_as_failed'] == 0,
        'looks_once_a_minute': 1 <= r['looks_in_3_min'] <= 5 and r['checks_in_3_min'] == 0,
        'check_now_answers': (r.get('check_now_answer_s') or 99) <= 45,
        'list_right_again_within_2_min': back is not None and back <= 120,
    }
    step('blackout', ok=r['anr'] == 0 and all(r['checks'].values()), **r)
    return dump_state(read_prefs()[1], 'blackout-end')


TRICKLE_PROFILE = {'name': 'github-trickle', 'rules': [
    {'id': 'github-raw', 'sni': [r'raw\.githubusercontent\.com'], 'action': 'direct',
     'trickle': {'after_down': 0, 'bytes': 60, 'every_s': 8}}]}


# The same list as PERF_BASE's perf-1.txt, served by jsDelivr: a host the trickle profile leaves fast.
JSD_PERF1 = 'https://cdn.jsdelivr.net/gh/0xRadikal/Telegram-Android@proxy-lists-emulator/.github/emulator/lists/perf-1.txt'


def age_list(part, ms):
    """The list whose link contains `part` was last updated (and tried) `ms` earlier: the app is stopped and its saved
    state rewritten by the app's own codec (DumpState --age), so the app's next start refreshes that list in the
    background. Returns the list's lastUpdatedAt as the app then has it, or None."""
    shell(f'am force-stop {PKG}')
    time.sleep(1)
    f = 'shared_prefs/mainconfig.xml'
    src = os.path.join(OUT, 'mainconfig-before-age.xml')
    with open(src, 'wb') as fh:
        fh.write(adb('exec-out', f'run-as {PKG} cat {f}').stdout)  # exec-out: the bytes as they are
    r = subprocess.run(['java', '-cp', DUMP_CP, 'DumpState', '--age', src, part, str(ms)], capture_output=True, timeout=120)
    if r.returncode != 0 or b'proxy_lists_v1' not in r.stdout:
        log('age_list failed:', r.stderr.decode('utf-8', 'replace')[-300:])
        return None
    subprocess.run(['adb', 'exec-in', f"run-as {PKG} sh -c 'cat > {f}'"], input=r.stdout, capture_output=True, timeout=60)
    lst = next((l for l in dump_state(read_prefs()[1], 'aged').get('lists', []) if part in (l.get('sourceValue') or '')), None)
    return lst.get('lastUpdatedAt') if lst else None


def pull_prefs(name):
    """The bytes of one of the app's preference files, as they are."""
    return adb('exec-out', f'run-as {PKG} cat shared_prefs/{name}.xml').stdout


def push_prefs(name, data):
    """Written by the app's own user, with the app stopped (it keeps its preferences in memory)."""
    subprocess.run(['adb', 'exec-in', f"run-as {PKG} sh -c 'cat > shared_prefs/{name}.xml'"], input=data, capture_output=True, timeout=60)


def failed_downloads(lc, since):
    """The app's log lines for failed list downloads at or after `since` (device ms): (seconds after since, reason)."""
    out = []
    for t, line in lc.lines_since(since, r'proxy lists: \S+ failed'):
        m = re.search(r'proxy lists: \S+ failed, (.*)$', line)
        out.append((round((t - since) / 1000, 1), (m.group(1) if m else line)[-110:]))
    return out


def wait_not_updating(seconds, every=3.0):
    """Polls the list card until it no longer says Updating: (seconds waited, still updating, the card's texts)."""
    t0 = time.time()
    texts = []
    while time.time() - t0 < seconds:
        time.sleep(every)
        texts = texts_now()
        if not any(x.startswith('Updating') for x in texts):
            return round(time.time() - t0), False, texts
    return round(time.time() - t0), True, texts


def sheet_said(texts):
    """What the add sheet says once its download is over: the list, or why it can't be added. None: still loading."""
    return next((x for x in texts if x.startswith("Can't") or x.startswith('Can\u2019t')
                 or ('proxies' in x and 'from' in x)), None)


def scenario_trickle(state, lc):
    """REVIEW R182 (lab). GitHub raw sends a little at a time from the first byte (60 bytes every 8 s, as a throttled
    link may): every read gets data before the 15 s read timeout, and a TLS handshake waits per read only, so only the
    overall limit (60 s for one download) ends such a download. (1) A new list's sheet left open on that link: how long
    until it says it can't, and what ended each attempt (the app's log). (2) The sheet opened again and closed after 15 s,
    the link then fast again: the closed sheet's connection must end at once (the lab notes when the app closed it), and
    Update on the other list must not wait behind it (all list downloads shared one thread then). (3) Update on the throttled
    link: how long until it says it can't (R183: its attempts share one minute); its Update button stays disabled
    meanwhile. (4) The link fast again: Update works. (5) R184: the list made due, the app restarted on the throttled
    link: its background refresh starts, and a list link from a fast host (jsDelivr) is opened meanwhile: how long its
    sheet waits behind the background download."""
    r = {}
    if not NETLAB:
        step('trickle', ok=False, error='NETLAB is not 1')
        return state
    sheet_link = 'tg://proxy?list=' + rfc3986_encode(PERF_BASE + 'perf-1.txt') + '&name=' + rfc3986_encode('Trickle test')
    r['proxy_screen'] = ensure_proxy_screen()
    # Rules apply to new connections, and the app keeps a GitHub connection alive between downloads: reset them first.
    netlab('/profile', TRICKLE_PROFILE)
    netlab('/kill', {})
    time.sleep(5)
    # (1) the sheet, left open
    d1 = device_ms()
    t1 = time.time()
    view(sheet_link)
    said = None
    while time.time() - t1 < 270:
        time.sleep(5)
        hit = sheet_said(texts_now())
        if hit:
            said = (round(time.time() - t1), hit)
            break
    r['sheet_said'] = said
    r['sheet_attempts'] = failed_downloads(lc, d1)
    screenshot('tr-01-sheet-outcome')
    shell('input keyevent KEYCODE_BACK')
    time.sleep(2)
    # (2) the sheet again, closed after 15 s; then the link is fast again, and only the app may end that connection
    r['proxy_screen_2'] = ensure_proxy_screen()
    netlab('/kill', {})
    time.sleep(3)
    _, since2 = lab_since(10 ** 9)
    view(sheet_link)
    time.sleep(15)
    r['sheet2_still_loading'] = sheet_said(texts_now()) is None
    shell('input keyevent KEYCODE_BACK')
    back_ms = int(time.time() * 1000)
    netlab('/profile', {'name': 'pass'})
    time.sleep(1)
    ensure_proxy_screen()
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    d2 = device_ms()
    r['update_tapped'] = tap_label('Update', attempts=2, exact=True) is not None
    waited, still, texts = wait_not_updating(120)
    r['update_after_cancel'] = {'waited_s': waited, 'still_updating': still,
                                'card': [x for x in texts if 'update' in x.lower() or "Can't" in x][:4],
                                'failed': failed_downloads(lc, d2)}
    screenshot('tr-02-update-after-cancel')
    conns, _ = lab_since(since2)
    r['sheet2_conns'] = [{'id': c['id'], 'opened_before_back_ms': back_ms - c['t0'], 'client_end': c.get('client_end'),
                          'closed_after_back_ms': (c['t0'] + c['client_end_ms'] - back_ms) if c.get('client_end_ms') is not None else None,
                          'end': c['end'], 'down': c['down']}
                         for c in conns if c.get('rule') == 'github-raw']
    # (3) Update on the throttled link
    netlab('/profile', TRICKLE_PROFILE)
    netlab('/kill', {})
    time.sleep(3)
    ensure_proxy_screen()
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    d3 = device_ms()
    t3 = time.time()
    tap_label('Update', attempts=2, exact=True)
    time.sleep(10)
    # While it runs, the card's Update button is disabled and dimmed (ProxyListPage: setEnabled(!updating)); the
    # "already running" bulletin belongs to the menus' Update Now. Run 50843164384 tapped it and waited for that bulletin.
    buttons = [n for n in ui_nodes() if (n['text'] or n['desc']).strip() == 'Update']
    r['update_button_while_running'] = [n['enabled'] for n in buttons]
    waited, still, texts = wait_not_updating(270, every=5)
    r['update_throttled'] = {'waited_s': round(time.time() - t3), 'still_updating': still,
                             'card': [x for x in texts if 'update' in x.lower() or "Can't" in x or 'failed' in x.lower()][:4],
                             'failed': failed_downloads(lc, d3)}
    lst = the_list(dump_state(read_prefs()[1], 'trickle-throttled')) or {}
    r['update_throttled']['lastError'] = lst.get('lastError')
    screenshot('tr-03-update-throttled')
    # (4) the link fast again
    netlab('/profile', {'name': 'pass'})
    netlab('/kill', {})
    time.sleep(2)
    ensure_proxy_screen()
    tap_tab_scrolling('Raydikalx Top 100')
    page_to_top()
    tap_label('Update', attempts=2, exact=True)
    waited, still, texts = wait_not_updating(90)
    lst = the_list(dump_state(read_prefs()[1], 'trickle-end')) or {}
    r['recovered'] = {'waited_s': waited, 'still_updating': still, 'lastError': lst.get('lastError')}
    screenshot('tr-04-recovered')
    # (5) REVIEW R184: a background refresh ahead of what the user waits for. Every list download ran on one thread.
    # The list of 100 is made due (last updated 7 h ago) and GitHub raw throttled again; the app's start refreshes it in
    # the background, and a list link the user opens meanwhile comes from jsDelivr, which the lab leaves fast.
    netlab('/profile', TRICKLE_PROFILE)
    d_age = device_ms()
    aged = age_list('top100.txt', 7 * 3600 * 1000)
    r['aged_by_h'] = round((d_age - aged) / 3600000.0, 1) if aged else None
    netlab('/kill', {})
    _, since5 = lab_since(10 ** 9)
    d5 = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    bg = None
    for _ in range(25):
        time.sleep(1)
        gh = [c for c in lab_since(since5)[0] if c.get('rule') == 'github-raw']
        if gh:
            bg = round((gh[0]['t0'] - d5) / 1000.0, 1)
            break
    r['background_download_started_s'] = bg
    t5 = time.time()
    view('tg://proxy?list=' + rfc3986_encode(JSD_PERF1) + '&name=' + rfc3986_encode('Queue test'))
    said5 = None
    while time.time() - t5 < 150:
        time.sleep(2)
        hit = sheet_said(texts_now())
        if hit:
            said5 = (round(time.time() - t5), hit)
            break
    r['sheet_behind_background'] = said5
    r['background_failed'] = failed_downloads(lc, d5)
    screenshot('tr-05-sheet-behind-background')
    shell('input keyevent KEYCODE_BACK')
    time.sleep(2)
    netlab('/profile', {'name': 'pass'})
    r['anr'] = len(APP_ANRS)
    closed = [c['closed_after_back_ms'] for c in r['sheet2_conns'] if c['closed_after_back_ms'] is not None]
    r['checks'] = {
        # REVIEW R183: a user-started download's attempts share one minute (the view and the polls add a few seconds).
        'sheet_ended_within_75s': said is not None and said[0] <= 75,
        'update_button_disabled_while_running': bool(r['update_button_while_running']) and not any(r['update_button_while_running']),
        'closed_sheet_connection_ended_within_3s': bool(closed) and min(closed) <= 3000,
        'update_after_cancel_within_60s': r['update_tapped'] and not r['update_after_cancel']['still_updating']
                                          and r['update_after_cancel']['waited_s'] <= 60,
        'throttled_update_ended_within_75s': not r['update_throttled']['still_updating'] and r['update_throttled']['waited_s'] <= 75,
        'recovered': not r['recovered']['still_updating'] and not r['recovered']['lastError'],
        # REVIEW R184: the sheet's list comes from a fast host; only a queue behind the background download slows it.
        'sheet_not_behind_background_within_15s': bg is not None and said5 is not None and said5[0] <= 15,
    }
    step('trickle', ok=r['anr'] == 0 and all(r['checks'].values()), **r)
    return dump_state(read_prefs()[1], 'trickle-end2')


def app_in_front():
    return PKG in shell('dumpsys activity activities | grep -m1 mResumedActivity')


def ensure_proxy_screen():
    """Proxy Settings on screen, from wherever the run is: the intro (after a restart before login), the login screen
    (its proxy button), a sheet (Back). Never Back at the app's root: run 50795437335 left Telegram for the launcher
    that way, and the rest of its scenario ran with the app in the background."""
    for _ in range(6):
        if not app_in_front():
            shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
            time.sleep(3)
            continue
        texts = texts_now()
        if 'Proxy Settings' in texts:
            return True
        if 'Start Messaging' in texts:
            tap_label('Start Messaging', attempts=2)
            time.sleep(4)
            continue
        if proxy_button_present():
            open_proxy_screen()
            time.sleep(2.5)
            continue
        shell('input keyevent KEYCODE_BACK')
        time.sleep(1.5)
    return 'Proxy Settings' in texts_now()


def test_all_and_wait(label, seconds=300, tag='testall'):
    """Test All on the list's tab, then waits until every proxy has a result newer than the tap (or the time is up).
    Returns (state, seconds taken, checked, total)."""
    ensure_proxy_screen()
    tap_tab_scrolling(label)
    tapped = None
    for _ in range(7):   # from the end of a 100-row list, one page_to_top is not enough (run 50910221353: never tapped)
        page_to_top()
        t0 = device_ms()
        tapped = tap_label('Test All', attempts=1, exact=True)
        if tapped is not None:
            break
    state, checked, total = {}, 0, 0
    if tapped is None:
        log('Test All was not found: no test')
        return dump_state(read_prefs()[1], tag), 0, 0, -1
    while (device_ms() - t0) / 1000 < seconds:
        time.sleep(8)
        state = dump_state(read_prefs()[1], tag)
        lst = the_list(state) or {}
        prox = state.get('proxies', {})
        total = len(lst.get('members', []))
        checked = len([m for m in lst.get('members', []) if prox.get(m['id'], {}).get('lastCheckAt', 0) >= t0])
        if total and checked >= total:
            break
    return state, round((device_ms() - t0) / 1000), checked, total


def verdict_counts(state):
    v = app_verdicts(state)
    lat = sorted(x[1] for x in v.values() if x[0] == 'available' and x[1] is not None)
    return {'available': len([1 for x in v.values() if x[0] == 'available']),
            'unavailable': len([1 for x in v.values() if x[0] == 'unavailable']),
            'median_ms': lat[len(lat) // 2] if lat else None}


def state_changes(lc, since):
    """Connection state changes the app logged since `since` (device ms): how often it lost and found Telegram."""
    return [re.search(STATE_RX, line).group(0) for _, line in lc.lines_since(since, STATE_RX)]


def check_outcomes(lc, since):
    """How the app's checks ended since `since` (device ms), from its log: counts, durations of the ones that answered,
    how many failures came at the engine's 10 s limit, and the most checks at once."""
    started, ok, failed, most = {}, [], [], 0
    for t, line in lc.lines_since(since, r'proxy lists: check '):
        m = re.search(r'check ([0-9a-f]+) started \(running (\d+), queued \d+\)', line)
        if m:
            started[m.group(1)] = t
            most = max(most, int(m.group(2)))
            continue
        m = re.search(r'check ([0-9a-f]+) (ok|failed)', line)
        if m and m.group(1) in started:
            (ok if m.group(2) == 'ok' else failed).append((t - started.pop(m.group(1))) / 1000.0)
    ok.sort()
    return {'answered': len(ok), 'failed': len(failed), 'failed_at_10s': len([d for d in failed if d >= 9.0]),
            'answer_s': [round(ok[int(len(ok) * q)], 1) for q in (0.5, 0.9)] + [round(ok[-1], 1)] if ok else None,
            'most_at_once': most, 'unfinished': len(started)}


def page_to_end(swipes=18):
    """The open list's end: with By speed, the proxies that did not answer are there."""
    w, h = SCREEN
    for _ in range(swipes):
        shell(f'input swipe {w // 2} {int(h * 0.8)} {w // 2} {int(h * 0.3)} 120')
        time.sleep(0.35)
    time.sleep(1.2)


def alone_checks(lc, ids, most=4):
    """Check Now, one at a time, on proxies of the open list that Test All called Unavailable: does each answer when
    it has the link to itself? {host:port: the app's final answer}. Decides whether too many checks at once made the
    verdict, or the network."""
    want = {'%s:%s' % tuple(i.split('|')[1:3]): i for i in ids}
    out = {}
    w, h = SCREEN
    page_to_end()
    for _ in range(16):
        if len(out) >= min(most, len(want)):
            break
        row = next((n for n in visible_rows() if n['text'].strip() in want and n['text'].strip() not in out), None)
        if row is None:
            shell(f'input swipe {w // 2} {int(h * 0.4)} {w // 2} {int(h * 0.7)} 700')  # a little back towards the top
            time.sleep(1)
            continue
        addr = row['text'].strip()
        long_press(row)
        t = device_ms()
        if tap_label('Check Now', attempts=2, exact=True) is None:
            out[addr] = 'no Check Now in the menu'
            shell('input keyevent KEYCODE_BACK')
            time.sleep(1)
            continue
        hit = wait_log(lc, r'proxy lists: check %s (ok, \d+ ms|failed( again)?\s*$)' % check_tag(want[addr]), t, 45)
        out[addr] = hit[1].split('proxy lists: check ')[-1].split(' ', 1)[-1] if hit else None
        time.sleep(3)
    return out


# Round 20: EDGE and GPRS as the whole device's link, shared by every connection (the `bps` of WEAK_PROFILES limits each
# connection alone, so 8 to 12 checks at once each got the whole rate; run 50854938123 measured that model).
SHARED_PROFILES = [
    ('edge-shared', {'default': {'action': 'direct', 'delay_ms': 150}, 'shared': {'down_bps': 6000, 'up_bps': 3000}}),
    ('gprs-shared', {'default': {'action': 'direct', 'delay_ms': 400, 'jitter_ms': 200}, 'shared': {'down_bps': 3500, 'up_bps': 1500}}),
    ('poor-2g-shared', {'default': {'action': 'direct', 'delay_ms': 600, 'jitter_ms': 300}, 'shared': {'down_bps': 1500, 'up_bps': 800}}),
]


def scenario_weakshared(state, lc):
    """The weak networks again, as one link that all connections share (SHARED_PROFILES)."""
    return scenario_weaknet(state, lc, SHARED_PROFILES, 'weakshared')


def scenario_fallback(state, lc):
    """REVIEW R210: a hundred quick answers, and a minute later the phone is on GPRS. Android calls both mobile data. Does
    Test All call the working proxies Unavailable?"""
    gprs = next(p for p in SHARED_PROFILES if p[0] == 'gprs-shared')
    return scenario_weaknet(state, lc, [('quick', {'default': {'action': 'direct'}}), gprs], 'fallback')


def last_results(lc, since, until=None):
    """Each proxy's last result in the app's log: {tag: 'ok' | 'failed'}. A first failure that waits for its second try is none."""
    out = {}
    for t, line in lc.lines_since(since, r'proxy lists: check [0-9a-f]+ (ok|failed)'):
        m = re.search(r'check ([0-9a-f]+) (ok|failed)(.*)', line)
        if m and 'second try' not in m.group(3) and (until is None or t <= until):
            out[m.group(1)] = m.group(2)
    return out


def scenario_changes(state, lc):
    """REVIEW R222, R223, R228, R229: the user changes the proxies while the app checks them.
    (A) A proxy of the list answers "Check Now", the last one to answer, and the user deletes it. Then every proxy falls
    silent, and Test All: the app asks now and then whether the network works. The deleted one must not be asked for that:
    neither in the app's log nor among the connections the lab sees.
    (B) A proxy with a wrong port in My Proxies: "Checking...". The user opens Telegram's own form and corrects it, and saves
    while the second try on the wrong port runs. The row must say Available, and still so when that try has failed. A list has
    the corrected proxy as well: it must stay in My Proxies, and in the list.
    (C) The user types in a proxy that the list has already, and is connected through it: its row must say so."""
    r = {}
    if not NETLAB:
        step('changes', ok=False, error='NETLAB is not 1')
        return state
    label = 'Raydikalx Top 100'
    is_ip = re.compile(r'^\d+\.\d+\.\d+\.\d+$')
    # (A)
    ensure_proxy_screen()
    tap_tab_scrolling(label)
    page_to_top()
    st = dump_state(read_prefs()[1], 'ch-before')
    in_use = ':'.join(current_key().split(':')[:2])
    ends = ['%s:%s' % tuple(i.split('|')[1:3]) for i in st.get('proxies', {})]
    ids = {'%s:%s' % tuple(m['id'].split('|')[1:3]): m['id'] for m in the_list(st)['members']}
    a, tried = {}, []
    for _ in range(4):
        for look in range(5):                                   # run 52197871967 looked once, saw no row at all, and left it at that
            rows = visible_rows()
            row = next((n for n in rows if n['text'].strip() in ids and n['text'].strip() not in tried + [in_use]
                        and is_ip.match(n['text'].strip().split(':')[0]) and ends.count(n['text'].strip()) == 1), None)
            if row is not None:
                break
            log('changes: no proxy to delete among', [n['text'].strip() for n in rows][:12], '| on screen:', ui_texts(ui_nodes())[:12])
            if look:
                swipe_up()                                      # the public list has its names and its twins on top at times (run 52461738175)
            time.sleep(2)
        if row is None:
            break
        addr = row['text'].strip()
        tried.append(addr)
        tag = check_tag(ids[addr])
        long_press(row)
        t = device_ms()
        if tap_label('Check Now', attempts=2, exact=True) is None:
            continue
        end = time.time() + 25
        while time.time() < end and not lc.lines_since(t, r'check %s (ok|failed again)' % tag):
            time.sleep(0.5)
        if not lc.lines_since(t, r'check %s ok' % tag):
            continue
        time.sleep(3.5)  # the bulletin goes
        row = next((n for n in visible_rows() if n['text'].strip() == addr), None)
        if row is None:
            continue
        long_press(row)
        if tap_label('Delete', attempts=2, exact=True) is None:
            continue
        a = {'tag': tag, 'deleted_at': device_ms()}
        time.sleep(7)    # and the one with Undo
        a['gone'] = ids[addr] not in dump_state(read_prefs()[1], 'ch-deleted').get('proxies', {})
        screenshot('ch-1-deleted')
        break
    if a:
        host, port = addr.split(':')
        _, since0 = lab_since(10 ** 9)
        netlab('/profile', {'name': 'silent', 'default': {'action': 'hang', 'hang_s': HANG_S}})
        netlab('/kill', {})
        t0 = device_ms()
        answers = [re.search(r'check ([0-9a-f]+) ok', x).group(1) for _, x in lc.lines_since(0, r'check [0-9a-f]+ ok')]
        a['answered_last'] = bool(answers) and answers[-1] == tag   # else the app has somebody else to ask
        for _ in range(7):
            page_to_top()
            if tap_label('Test All', attempts=1, exact=True) is not None:
                break
        looks = []
        end = time.time() + 330
        while time.time() < end and len(looks) < 3:
            time.sleep(5)
            looks = lc.lines_since(t0, r'does the network work\? asking|an outage\? asking')
        conns, _ = lab_since(since0)
        a['looks'] = [x[x.index('proxy lists: ') + 13:][:90] for _, x in looks][:6]
        a['looks_after_s'] = [round((t - t0) / 1000) for t, _ in looks][:6]
        a['asked_after_all'] = len(lc.lines_since(a['deleted_at'] + 1000, r'(check %s started|asking.* %s\b)' % (tag, tag)))
        a['lab_saw_it'] = len([c for c in conns if c['host'] == host and str(c['port']) == port])
        a['lab_connections'] = len(conns)
        screenshot('ch-2-silent')
        netlab('/profile', {'name': 'pass'})
        netlab('/kill', {})
        wait_connected(lc, device_ms(), timeout=60)
        a['ok'] = bool(a['gone'] and a['looks'] and a['answered_last'] and a['asked_after_all'] == 0 and a['lab_saw_it'] == 0)
    r['deleted'] = a
    # (B)
    b = {}
    st = dump_state(read_prefs()[1], 'ch-edit-before')
    good = next((g[2] for g in best_working(st) if is_ip.match(g[2].split('|')[1]) and g[2].split('|')[2] not in ('81', '80')
                 and '%s:%s' % tuple(g[2].split('|')[1:3]) != in_use), None)
    if good:
        _, host, port = good.split('|')[:3]
        wrong = good.replace('|%s|%s|' % (host, port), '|%s|81|' % host)
        old, title, title2 = check_tag(wrong), host + ':81', '%s:%s' % (host, port)
        netlab('/profile', {'name': 'wrong-port', 'rules': [{'id': 'wrong', 'ips': [host], 'ports': [81], 'action': 'hang', 'hang_s': HANG_S}]})
        ensure_proxy_screen()
        tap_tab('My Proxies')
        page_to_top()
        t_add = device_ms()
        if tap_label('Add Proxy', attempts=2, exact=True) is not None and tap_label('Paste Links', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            type_text(link_of(wrong))
            time.sleep(1)
            tap_label('Add', attempts=2, exact=True)
            time.sleep(1.5)
        nodes = ui_nodes()
        n = next((x for x in nodes if (x['text'] or '').strip() == title), None)
        if n is None:
            page_to_top()
            nodes = ui_nodes()
            n = next((x for x in nodes if (x['text'] or '').strip() == title), None)
        b['row_there'] = n is not None
        if n is not None:
            b['row_said'] = row_status(nodes, n)[0]
            info = next((x for x in nodes if x['desc'] == 'Edit' and x['b'][1] <= n['b'][3] and x['b'][3] >= n['b'][1]), None)
            b['form_opened'] = info is not None
            if info is not None:
                tap_timed(info)
                time.sleep(1.5)
                field = next((x for x in ui_nodes() if x['cls'].endswith('EditText') and x['text'].strip() == '81'), None)
                if field is not None:
                    tap_timed(field)
                    time.sleep(0.6)
                    shell('input keyevent KEYCODE_MOVE_END KEYCODE_DEL KEYCODE_DEL KEYCODE_DEL')
                    shell('input text %s' % port)
                    time.sleep(0.6)
                nodes = ui_nodes()
                b['typed'] = any(x['cls'].endswith('EditText') and x['text'].strip() == port for x in nodes)
                screenshot('ch-3-form')
                save = find(nodes, 'Save', exact=True)
                if save is not None:
                    # On the device: a second try takes only 5 s now (R252), and from here the line was seen after 6 (run 52366460014).
                    x, y = (save['b'][0] + save['b'][2]) // 2, (save['b'][1] + save['b'][3]) // 2
                    if not lc.lines_since(t_add, r'check %s started.*second try' % old):
                        shell("timeout 40 logcat -T 1 -m 1 -e 'check %s started.*second try' > /dev/null; input tap %d %d" % (old, x, y), timeout=60)
                    else:
                        tap_timed(save)
                    t_save = device_ms()
                    time.sleep(1)
                    started = lc.lines_since(t_add, r'check %s started.*second try' % old)
                    b['second_try_runs'] = bool(started) and not [e for e in lc.lines_since(t_add, r'check %s failed again' % old) if e[0] <= t_save]
                    b['saved_after_s'] = round((t_save - started[0][0]) / 1000, 1) if started else None
                    time.sleep(1.5)
                    b['at_once'] = wait_row_status(title2, ('Available',), 9)
                    screenshot('ch-4-saved')
                    while started and device_ms() < started[0][0] + 13_000:
                        time.sleep(0.5)
                    b['when_the_old_check_has_ended'] = wait_row_status(title2, ('Available',), 1)
                    time.sleep(8)
                    b['later'] = wait_row_status(title2, ('Available',), 1)
                    screenshot('ch-5-later')
                    b['old_one_asked_again'] = len(lc.lines_since(t_save, r'check %s started' % old))
                    st = dump_state(read_prefs()[1], 'ch-edited')
                    b['in'] = sorted(l.get('title') or l.get('id') for l in st.get('lists', []) if any(m['id'] == good for m in l['members']))
                    b['app_log'] = [e for e in app_events(lc, t_save) if old in e[1] or check_tag(good) in e[1]][:12]
                    # Whether the second try still ran is luck since R252 (5 s, and the form takes longer): the simulator has that case.
                    b['ok'] = bool(b['typed'] and b['old_one_asked_again'] == 0 and len(b['in']) == 2 and all(
                        (b[k] or (None,))[0] == 'Available' for k in ('at_once', 'when_the_old_check_has_ended', 'later')))
        netlab('/profile', {'name': 'pass'})
    r['edited'] = b
    # (C)
    c = {}
    st = dump_state(read_prefs()[1], 'ch-type-before')
    in_use = ':'.join(current_key().split(':')[:2])
    other = next((g[2] for g in best_working(st) if is_ip.match(g[2].split('|')[1]) and g[2] != good and len(g[2].split('|')[5]) <= 40
                  and '%s:%s' % tuple(g[2].split('|')[1:3]) != in_use), None)
    if other:
        _, host, port, _, _, secret = other.split('|')
        title = '%s:%s' % (host, port)
        ensure_proxy_screen()
        tap_tab('My Proxies')
        page_to_top()
        if tap_label('Add Proxy', attempts=2, exact=True) is not None and tap_label('Enter Manually', attempts=2, exact=True) is not None:
            time.sleep(1.5)
            tap_label('MTProto Proxy', attempts=2, exact=True)
            time.sleep(1)
            c['typed'] = len([x for x in ui_nodes() if x['cls'].endswith('EditText')]) >= 3 and all(
                [type_exactly(i, text) for i, text in enumerate((host, port, secret))])
            screenshot('ch-6-typed-in')
            t = device_ms()
            tap_label('Save', attempts=2, exact=True)
            wait_connected(lc, t, timeout=30)
            time.sleep(2)
            c['in_use'] = proxy_key(current_proxy(read_prefs()[1])).startswith(title + ':')
            page_to_top()
            c['row'] = wait_row_status(title, ('Connected',), 15)
            c['connected_rows'] = sum(1 for x in ui_nodes() if (x['text'] or '').strip() == 'Connected')
            screenshot('ch-7-in-use')
            c['ok'] = bool(c['typed'] and c['in_use'] and (c['row'] or (None,))[0] == 'Connected')
    r['typed_in'] = c
    r['anr'] = len(APP_ANRS)
    step('changes', ok=bool(a.get('ok') and b.get('ok') and c.get('ok') and r['anr'] == 0), **r)
    return dump_state(read_prefs()[1], 'changes-end')


def scenario_tunnels(state, lc):
    """REVIEW R212, R215, R216: the phone loses its network while the user looks at the proxy screen. In a tunnel nothing
    passes: open connections stay open, new ones get no answer. The list's tab is open, after a sweep in which nearly all
    answered. (1) Auto-switch on, 5 s, and a tunnel of 100 s: auto-switch asks one proxy after the other, and their rows say
    Unavailable. Seconds after the tunnel until every proxy that had answered says Available again (5 minutes at most).
    (2) Auto-switch off: Test All, and 2 s later a tunnel of 22 s, a slow station of 6 s, and a tunnel of 22 s. A minute and
    a half after that: which of the proxies that had answered are stored as failed? (3) The same with Auto-switch on."""
    r = {}
    if not NETLAB:
        step('tunnels', ok=False, error='NETLAB is not 1')
        return state
    label = 'Raydikalx Top 100'
    clean = [i for i, v in app_verdicts(dump_state(read_prefs()[1], 'tu-clean')).items() if v[0] == 'available']
    tags = {check_tag(i): i for i in clean}
    r['clean_available'] = len(clean)

    def tunnel():
        netlab('/profile', {'name': 'tunnel', 'default': {'action': 'hang', 'hang_s': HANG_S}})
        return netlab('/freeze', {}).get('frozen', 0)

    def wrong(since):
        return sorted(tags[t] for t, x in last_results(lc, since).items() if x == 'failed' and t in tags)

    def until_right(since, seconds):
        t0 = device_ms()
        while (device_ms() - t0) / 1000 < seconds:
            if not wrong(since):
                return round((device_ms() - t0) / 1000)
            time.sleep(3)
        return None
    # (1)
    ensure_proxy_screen()
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = set_rotation_timeout_index(0)
    t_re = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    c = wait_connected(lc, t_re, timeout=60)
    r['restarted_connected_ms'] = (c - t_re) if c else None
    ensure_proxy_screen()
    tap_tab_scrolling(label)
    time.sleep(15)
    one = {}
    t0 = device_ms()
    one['frozen'] = tunnel()
    time.sleep(100)
    one['rows_in_the_tunnel'] = rows_saying()
    screenshot('tu-1-tunnel')
    one['say_unavailable'] = len(wrong(t0))
    netlab('/profile', {'name': 'pass'})
    t_out = device_ms()
    one['all_right_after_s'] = until_right(t0, 300)
    one['still_wrong'] = len(wrong(t0))
    c = wait_connected(lc, t_out, timeout=30)
    one['connected_after_s'] = round((c - t_out) / 1000, 1) if c else None
    one['rows_then'] = rows_saying()
    one['checks'] = check_outcomes(lc, t0)
    one['app_log'] = [e for e in app_events(lc, t0) if not e[1].startswith('check ')][:40]
    screenshot('tu-1-after')
    r['one_tunnel'] = one
    # (2), (3)
    for name, on in (('off', False), ('on', True)):
        two = {}
        ensure_proxy_screen()
        tap_tab('My Proxies')
        page_to_top()
        two['auto_switch'] = ensure_rotation_on() if on else not ensure_rotation_off()
        tap_tab_scrolling(label)
        time.sleep(20)
        tapped, t0 = None, 0
        for _ in range(7):
            page_to_top()
            t0 = device_ms()
            tapped = tap_label('Test All', attempts=1, exact=True)
            if tapped is not None:
                break
        two['test_all_tapped'] = tapped is not None
        time.sleep(2)
        tunnel()
        time.sleep(22)
        netlab('/profile', {'name': 'station', 'default': {'action': 'direct', 'delay_ms': 1200}})
        time.sleep(6)
        tunnel()
        time.sleep(22)
        two['say_unavailable'] = len(wrong(t0))
        netlab('/profile', {'name': 'pass'})
        two['all_right_after_s'] = until_right(t0, 90)
        time.sleep(0 if two['all_right_after_s'] is None else max(0, 90 - two['all_right_after_s']))
        two['still_wrong'] = len(wrong(t0))
        now = app_verdicts(dump_state(read_prefs()[1], 'tu-' + name))
        two['stored_as_failed'] = len([i for i in clean if now.get(i, ('gone',))[0] == 'unavailable'])
        two['checks'] = check_outcomes(lc, t0)
        two['rows_then'] = rows_saying()
        two['app_log'] = [e for e in app_events(lc, t0) if not e[1].startswith('check ')][:40]
        screenshot('tu-2-' + name)
        r['two_tunnels_auto_switch_' + name] = two
    r['anr'] = len(APP_ANRS)
    ok = r['anr'] == 0 and one['say_unavailable'] > 0 and one['all_right_after_s'] is not None and one['all_right_after_s'] <= 120 and one['still_wrong'] <= 1
    for name in ('off', 'on'):
        two = r['two_tunnels_auto_switch_' + name]
        ok = ok and two['test_all_tapped'] and two['still_wrong'] <= 1 and two['stored_as_failed'] <= 1  # one may really go down meanwhile
    step('tunnels', ok=bool(ok), **r)
    return dump_state(read_prefs()[1], 'tunnels-end')


def scenario_weaknet(state, lc, profiles=None, name_of_step='weaknet'):
    """Weak, slow and broken networks, every connection of the device through the lab, with the list of 100 and a proxy
    in use. For each network: Test All (how long, and how many answer, against the clean run's sweep), Telegram's
    connection through the proxy in use (state changes), and Auto-switch's moves (on, at its shortest timeout).
    satellite: 1.4 s round trips with jitter; edge: about 48 kbit/s; gprs: 28 kbit/s and 0.8 s round trips;
    dying-links: every connection is cut 3 to 12 s after it starts; flap: 20 s up, 10 s down."""
    r = {}
    if not NETLAB:
        step(name_of_step, ok=False, error='NETLAB is not 1')
        return state
    label = 'Raydikalx Top 100'
    clean_state = dump_state(read_prefs()[1], 'wn-clean')
    clean = verdict_counts(clean_state)
    clean_ok = [i for i, v in app_verdicts(clean_state).items() if v[0] == 'available']
    r['clean'] = clean
    r['rotation_on'] = ensure_rotation_on()
    r['timeout_index'] = set_rotation_timeout_index(0)  # stops the app to write its prefs
    t_re = device_ms()
    shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
    wait_connected(lc, t_re, timeout=60)
    time.sleep(3)
    ensure_proxy_screen()
    profiles = profiles or [
        ('satellite', {'default': {'action': 'direct', 'delay_ms': 700, 'jitter_ms': 300}}),
        ('edge', {'default': {'action': 'direct', 'bps': 6000, 'delay_ms': 150}}),
        ('gprs', {'default': {'action': 'direct', 'bps': 3500, 'delay_ms': 400, 'jitter_ms': 200}}),
        ('dying-links', {'default': {'action': 'direct', 'die_after_s': [3, 12]}}),
        ('flap', {'default': {'action': 'direct'}, 'flap': {'up_s': 20, 'down_s': 10}}),
    ]
    out = {}
    for name, prof in profiles:
        netlab('/profile', dict(prof, name=name))
        netlab('/kill', {})
        t = device_ms()
        cur0 = proxy_key(current_proxy(read_prefs()[1]))
        st, secs, checked, total = test_all_and_wait(label, seconds=420, tag='wn-' + name)
        counts = verdict_counts(st)
        checks = check_outcomes(lc, t)
        now = app_verdicts(st)
        lost = [i for i in clean_ok if now.get(i, ('gone', None))[0] == 'unavailable']
        time.sleep(45)  # the connection, after the checks, and those that are asked once more by themselves (REVIEW R227)
        cur1 = proxy_key(current_proxy(read_prefs()[1]))
        changes = state_changes(lc, t)
        later = app_verdicts(dump_state(read_prefs()[1], 'wn-later-' + name))
        still_lost = [i for i in clean_ok if later.get(i, ('gone', None))[0] == 'unavailable']
        once_more = [e for _, e in app_events(lc, t) if 'once more, by itself' in e]
        out[name] = {'test_all_s': secs, 'checked': '%d/%d' % (checked, total), 'available': counts['available'],
                     'median_ms': counts['median_ms'], 'lost_vs_clean': clean['available'] - counts['available'],
                     'state_changes': len(changes), 'connected_at_end': bool(changes and changes[-1].endswith('-> 3')) or not changes,
                     'proxy_changed': cur0 != cur1, 'checks': checks,
                     'answered_clean_unavailable_now': len(lost), 'unavailable_45_s_later': len(still_lost), 'asked_once_more': len(once_more)}
        screenshot('wn-' + name)
        if still_lost:
            ensure_proxy_screen()
            tap_tab_scrolling(label)
            out[name]['alone_on_the_same_link'] = alone_checks(lc, still_lost)
        log('weaknet', name, out[name])
    r['networks'] = out
    t = device_ms()   # before the reset: on a fast link the app is back before the clock could be read after it
    netlab('/profile', {'name': 'pass'})
    netlab('/kill', {})
    r['reconnected_ms'] = (lambda c: c - t if c else None)(wait_connected(lc, t, timeout=90))
    r['anr'] = len(APP_ANRS)
    # Of the proxies that answered on the clean network, none or next to none may be called Unavailable (R189, R210). A 2G
    # link of 12 kbit/s cannot carry even two checks at once for sure.
    r['called_dead'] = {k: v['answered_clean_unavailable_now'] for k, v in out.items()}
    r['called_dead_later'] = {k: v['unavailable_45_s_later'] for k, v in out.items()}
    step(name_of_step, ok=r['anr'] == 0 and r['reconnected_ms'] is not None and all(n <= 5 for k, n in r['called_dead'].items() if '2g' not in k)
         and all(n <= 2 for k, n in r['called_dead_later'].items() if '2g' not in k), **r)
    return dump_state(read_prefs()[1], name_of_step + '-end')


MIRRORED = PERF_BASE + 'mirrored.txt'   # two mirrors: one.txt on cdn.jsdelivr.net and on fastly.jsdelivr.net
SNI_GITHUB = r'raw\.githubusercontent\.com'
SNI_JSDELIVR = r'(cdn|fastly)\.jsdelivr\.net'


def mirrored_list(state):
    return next((l for l in state.get('lists', []) if 'mirrored.txt' in (l.get('sourceValue') or '')), None)


def scenario_mirrors(state, lc):
    """SPEC §5.1 mirrors when GitHub raw is blocked, as filtering may do (REVIEW R183). A list with two mirrors (one.txt
    on cdn. and on fastly.jsdelivr.net) is added while every host works. Then Update on its card: (a) GitHub raw cut
    right after its first bytes (a DPI reset): the update must come from a mirror, at once; (b) GitHub raw throttled:
    from a mirror after the primary's minute; (c) every host throttled: how long the card says Updating (with a minute
    for each mirror it was three). A mirror's update shows as the list's proxies becoming one.txt's one proxy; an
    update with every host working must bring the primary's two back (R185: its 304 kept the mirror's copy)."""
    r = {}
    if not NETLAB:
        step('mirrors', ok=False, error='NETLAB is not 1')
        return state
    label = 'Mirrored'
    netlab('/profile', {'name': 'pass'})
    ensure_proxy_screen()
    r['added'] = add_via_sheet('tg://proxy?list=' + rfc3986_encode(MIRRORED) + '&name=' + rfc3986_encode(label), 'mir-add')
    lst = mirrored_list(dump_state(read_prefs()[1], 'mir-added')) or {}
    r['mirrors_learned'] = len(lst.get('mirrors') or [])
    cases = [
        ('github-reset', [{'id': 'github-raw', 'sni': [SNI_GITHUB], 'action': 'direct', 'reset_after': 1}]),
        ('github-throttled', [{'id': 'github-raw', 'sni': [SNI_GITHUB], 'action': 'direct',
                               'trickle': {'after_down': 0, 'bytes': 60, 'every_s': 8}}]),
        ('all-throttled', [{'id': 'github-raw', 'sni': [SNI_GITHUB], 'action': 'direct',
                            'trickle': {'after_down': 0, 'bytes': 60, 'every_s': 8}},
                           {'id': 'jsdelivr', 'sni': [SNI_JSDELIVR], 'action': 'direct',
                            'trickle': {'after_down': 0, 'bytes': 60, 'every_s': 8}}]),
    ]
    out = {}
    for name, rules in cases:
        # Back to the list's own two proxies, from GitHub raw while it works: each case starts from the primary's content.
        netlab('/profile', {'name': 'pass'})
        netlab('/kill', {})
        time.sleep(11)   # Update Now is debounced for 10 s
        ensure_proxy_screen()
        tap_tab_scrolling(label)
        page_to_top()
        tap_label('Update', attempts=2, exact=True)
        wait_not_updating(60, every=2)
        before = mirrored_list(dump_state(read_prefs()[1], 'mir-before-' + name)) or {}
        netlab('/profile', {'name': 'mir-' + name, 'rules': rules})
        netlab('/kill', {})
        time.sleep(11)
        ensure_proxy_screen()
        tap_tab_scrolling(label)
        page_to_top()
        d0 = device_ms()
        t0 = time.time()
        tap_label('Update', attempts=2, exact=True)
        waited, still, texts = wait_not_updating(330, every=2)
        after = mirrored_list(dump_state(read_prefs()[1], 'mir-after-' + name)) or {}
        members = [m['id'] for m in after.get('members', [])]
        out[name] = {'s': round(time.time() - t0), 'still_updating': still,
                     'members_before': len(before.get('members', [])),
                     # From the primary's two proxies to one.txt's one: only a mirror makes that change.
                     'from_mirror': len(before.get('members', [])) == 2 and len(members) == 1 and '|one.invalid|' in members[0],
                     'lastError': after.get('lastError'),
                     'failed': failed_downloads(lc, d0)[:8]}
        screenshot('mir-' + name)
        log('mirrors', name, out[name])
    r['cases'] = out
    netlab('/profile', {'name': 'pass'})
    netlab('/kill', {})
    r['anr'] = len(APP_ANRS)
    r['checks'] = {
        'added_with_two_mirrors': bool(r['added']) and r['mirrors_learned'] == 2,
        # R185: after a mirror's update, the update with every host working brings the primary's own content back.
        'primary_content_back_before_each_case': all(c['members_before'] == 2 for c in out.values()),
        'reset_github_saved_by_a_mirror_within_20s': out['github-reset']['from_mirror'] and out['github-reset']['s'] <= 20,
        'throttled_github_saved_by_a_mirror_within_75s': out['github-throttled']['from_mirror'] and out['github-throttled']['s'] <= 75,
        # R183: the primary's minute, then the mirrors' minute.
        'all_throttled_ends_within_135s': not out['all-throttled']['still_updating'] and out['all-throttled']['s'] <= 135,
    }
    step('mirrors', ok=r['anr'] == 0 and all(r['checks'].values()), **r)
    return dump_state(read_prefs()[1], 'mirrors-end')


def scenario_dnsfail(state, lc):
    """DNS that lies or fails, as in Iran (OONI: NXDOMAIN and timeouts for raw.githubusercontent.com; the censor's DNS
    answers 10.10.34.36 for blocked names): the list's update for each case, and how the app says what went wrong.
    Then the proxies that have a host name, when no name resolves: do their checks still work (tgnet resolves proxy
    host names over HTTPS itself, falling back to the system)?"""
    r = {}
    if not NETLAB:
        step('dnsfail', ok=False, error='NETLAB is not 1')
        return state
    label = 'Raydikalx Top 100'
    cases = [('poison', {'name': r'raw\.githubusercontent\.com', 'action': 'poison', 'ip': '10.10.34.36'}),
             ('nxdomain', {'name': r'raw\.githubusercontent\.com', 'action': 'nxdomain'}),
             ('no-answer', {'name': r'raw\.githubusercontent\.com', 'action': 'drop'})]
    out = {}
    for name, rule in cases:
        netlab('/profile', {'name': 'dns-' + name, 'dns': [rule],
                            'rules': [{'id': 'blockpage', 'hosts': ['10.10.34.36'], 'action': 'refuse'}]})
        # The device caches answers: a new network state drops them (airplane off and on clears the resolver cache).
        airplane(True)
        time.sleep(3)
        airplane(False)
        time.sleep(8)
        ensure_proxy_screen()
        tap_tab_scrolling(label)
        page_to_top()
        t = time.time()
        tap_label('Update', attempts=2, exact=True)
        # Pictures, not screen dumps: these came every 6 s and never saw the message (runs 50916185474 and 51439273301).
        told = bulletin_box('dns-said-' + name, seconds=150)
        said = next((x for x in texts_now() if "Can't" in x or 'Can’t' in x), None)
        said_after = round(time.time() - t)
        time.sleep(3)
        st = dump_state(read_prefs()[1], 'dns-' + name)
        lst = the_list(st) or {}
        out[name] = {'told': told, 'told_after_s': said_after, 'said': said, 'lastError': lst.get('lastError')}
        screenshot('dns-' + name)
    r['update'] = out
    # The proxies that have a host name. Telegram resolves those itself: an HTTPS request to www.google.com/resolve
    # first (1 s to connect, 2 s to read), then the system's resolver (ConnectionsManager.ResolveHostByNameTask).
    ips, servers, names = list_proxy_hosts(list_url(), state)
    r['proxies_with_host_names'] = len(names)
    nx = [{'name': '^(' + '|'.join(re.escape(n) for n in names) + r')\.?$', 'action': 'nxdomain'}] if names else []
    doh = {'id': 'doh', 'sni': [r'^www\.google\.com$', r'^dns\.google(\.com)?$', r'cloudflare-dns\.com$'], 'action': 'hang'}
    out2 = {}
    for phase, rules in (('system-dns-fails', []), ('system-dns-fails-google-blocked', [doh])) if names else ():
        netlab('/profile', {'name': phase, 'dns': nx, 'rules': rules})
        shell(f'am force-stop {PKG}')   # Telegram keeps resolved names in memory for 5 minutes
        airplane(True)                  # and Android's resolver keeps them too
        time.sleep(3)
        airplane(False)
        time.sleep(8)
        netlab('/kill', {})
        shell(f'am start -W -n {PKG}/{ACTIVITY}', timeout=90)
        time.sleep(4)
        ensure_proxy_screen()
        t_host, t_dev = int(time.time() * 1000), device_ms()
        st, secs, checked, total = test_all_and_wait(label, tag='dns-' + phase)
        named = [v[0] for i, v in app_verdicts(st).items() if i.split('|')[1] in names]
        other = [v[0] for i, v in app_verdicts(st).items() if i.split('|')[1] not in names]
        dns = netlab('/dns?since=%d' % t_host)['entries']
        out2[phase] = {'test_all_s': secs, 'checked': '%d/%d' % (checked, total),
                       'named': {k: named.count(k) for k in sorted(set(named))},
                       'addresses': {k: other.count(k) for k in sorted(set(other))},
                       'checks': check_outcomes(lc, t_dev),
                       'nxdomain_answers': len([e for e in dns if e.get('action') == 'nxdomain'])}
        screenshot('dns-' + phase)
        log('dnsfail', phase, out2[phase])
    r['host_names'] = out2
    netlab('/profile', {'name': 'pass'})
    r['anr'] = len(APP_ANRS)
    step('dnsfail', ok=r['anr'] == 0 and all(v['told'] for v in out.values()), **r)
    return dump_state(read_prefs()[1], 'dnsfail-end')


def scenario_countries(state, lc):
    """The app on other countries' networks: every connection of the device leaves through one exit (a V2Ray config of
    that country; labcheck in the same run measures where each one really leaves and whether Telegram answers there).
    Per exit: whether Telegram connects without a proxy, Test All on the list of 100 (how many answer, how fast), and
    the list's own update."""
    r = {}
    if not NETLAB:
        step('countries', ok=False, error='NETLAB is not 1')
        return state
    label = 'Raydikalx Top 100'
    eg = json.load(open(os.path.join(OUT, 'netlab-egress.json'), encoding='utf-8')) if os.path.exists(os.path.join(OUT, 'netlab-egress.json')) else None
    if not eg:
        codes = [c.strip() for c in os.environ.get('NETLAB_COUNTRIES', 'IR,RU,TR,AE,TM,CN,DE').split(',') if c.strip()]
        eg, _ = egress_links(codes)
        netlab('/egress', eg, timeout=600)
    probe = netlab('/egress/probe', {}, timeout=900)
    usable = []
    for x in eg:
        p = probe.get(x['name'])
        if p and p['exit'].get('ok'):
            kv = dict(l.split('=', 1) for l in (p['exit'].get('body') or '').splitlines() if '=' in l)
            usable.append((x['name'], kv.get('loc'), any(v.get('ok') for k, v in p.items() if k.startswith('tg_'))))
    r['usable_exits'] = usable
    per_country = {}
    out = {}
    # One exit per country where the traffic really leaves (labcheck, run 50790395766: 22 configs of 9 countries left
    # in only 5: NL, DE, TR, FI, SG), so the run fits the job's 80 minutes. The configs keep the order of
    # NETLAB_COUNTRIES, so Iran's come first.
    for name, cc, tg_ok in usable:
        if per_country.get(cc, 0) >= 1:
            continue
        per_country[cc] = per_country.get(cc, 0) + 1
        netlab('/profile', {'name': 'via-' + name, 'default': {'action': 'egress', 'egress': name}})
        netlab('/kill', {})
        st, secs, checked, total = test_all_and_wait(label, seconds=300, tag='cc-' + name)
        counts = verdict_counts(st)
        tap_label('Update', attempts=2, exact=True)
        said = None
        for _ in range(18):
            time.sleep(5)
            said = next((x for x in texts_now() if "Can't" in x or 'Can’t' in x or 'up to date' in x or 'updated ·' in x), None)
            if said:
                break
        out[name] = {'exit_country': cc, 'telegram_direct_ok': tg_ok, 'test_all_s': secs, 'checked': '%d/%d' % (checked, total),
                     'available': counts['available'], 'median_ms': counts['median_ms'], 'update': said}
        screenshot('cc-' + name)
        log('countries', name, out[name])
    r['exits'] = out
    netlab('/profile', {'name': 'pass'})
    netlab('/kill', {})
    r['anr'] = len(APP_ANRS)
    step('countries', ok=r['anr'] == 0 and bool(out), **r)
    return dump_state(read_prefs()[1], 'countries-end')


def main():
    lc_holder = []
    code = 0
    try:
        if SCENARIOS == ['r24']:
            scenario_r24(lc_holder)
            return
        if NETLAB:
            # One path through the lab: the mobile network. Android dropped the emulator's Wi-Fi mid-run twice (its DNS
            # stopped answering), and the switch to mobile data became part of the test. Both paths go through the lab.
            shell('svc wifi disable')
            time.sleep(4)
            RESULTS['netlab_network'] = shell('dumpsys connectivity | grep -m3 -E "Active default network|NetworkAgentInfo"')[:400]
        if SCENARIOS == ['handshake']:
            scenario_handshake(lc_holder)
            return
        lc = setup(lc_holder)
        state = add_list()
        if state is None:
            # The phone test saw "Can't update" a few times before it worked: two more tries, as a user would.
            for i in range(2):
                time.sleep(20)
                state = add_list()
                if state:
                    break
        if state is None:
            raise RuntimeError('the list could not be added')
        if 'sweep' in SCENARIOS:
            state = scenario_sweep(state, lc)
        if 'cardage' in SCENARIOS:
            state = scenario_cardage(state, lc)
        if 'ui' in SCENARIOS:
            state = scenario_ui(state, lc)
        if 'menu' in SCENARIOS:
            state = scenario_menu(state, lc)
        if 'manual' in SCENARIOS:
            state = scenario_manual(state, lc)
        if 'listedit' in SCENARIOS:
            state = scenario_listedit(state, lc)
        if 'perf' in SCENARIOS:
            state = scenario_perf(state, lc)
        if 'uiaudit' in SCENARIOS:
            state = scenario_uiaudit(state, lc)
        if 'round16' in SCENARIOS:
            state = scenario_round16(state, lc)
        if 'm5cards' in SCENARIOS:
            state = scenario_m5cards(state, lc)  # before m5curator and m5share: those add the curated list too
        if 'm5curator' in SCENARIOS:
            state = scenario_m5curator(state, lc)
        if 'm5share' in SCENARIOS:
            state = scenario_m5share(state, lc)
        if 'rtl' in SCENARIOS:
            state = scenario_rtl(state, lc)
        if 'usetoggle' in SCENARIOS:
            state = scenario_usetoggle(state, lc)
        if 'presshold' in SCENARIOS:
            state = scenario_presshold(state, lc)
        if 'tapanim' in SCENARIOS:
            state = scenario_tapanim(state, lc)
        if 'round14' in SCENARIOS:
            state = scenario_round14(state, lc)
        if 'round13' in SCENARIOS:
            state = scenario_round13(state, lc)
        if 'jump' in SCENARIOS:
            scenario_jump(state, lc)
        if 'round12' in SCENARIOS:
            state = scenario_round12(state, lc)
        if 'menustress' in SCENARIOS:
            state = scenario_menustress(state, lc)
        if 'evidence' in SCENARIOS:
            state = scenario_evidence(state, lc)
        if 'loginbutton' in SCENARIOS:
            state = scenario_loginbutton(state, lc)
        if 'slownet' in SCENARIOS:
            state = scenario_slownet(state, lc)
        if 'failover' in SCENARIOS:
            state = scenario_failover(state, lc)
        if 'blip' in SCENARIOS:
            state = scenario_blip(state, lc)
        if 'sticky' in SCENARIOS:
            state = scenario_sticky(state, lc)
        if 'pindrop' in SCENARIOS:
            state = scenario_pindrop(state, lc)
        if 'slowpath' in SCENARIOS:
            state = scenario_slowpath(state, lc)
        if 'labcheck' in SCENARIOS:
            state = scenario_labcheck(state, lc)
        if 'trickle' in SCENARIOS:
            state = scenario_trickle(state, lc)
        if 'deadlist' in SCENARIOS:
            state = scenario_deadlist(state, lc)
        if 'refreshtap' in SCENARIOS:
            state = scenario_refreshtap(state, lc)
        if 'deadpage' in SCENARIOS:
            state = scenario_deadpage(state, lc)
        if 'fastdead' in SCENARIOS:
            state = scenario_fastdead(state, lc)
        if 'longaway' in SCENARIOS:
            state = scenario_longaway(state, lc)
        if 'otherlist' in SCENARIOS:
            state = scenario_otherlist(state, lc)
        if 'front' in SCENARIOS:
            state = scenario_front(state, lc)
        if 'vanish' in SCENARIOS:
            state = scenario_vanish(state, lc)
        if 'comeback' in SCENARIOS:
            state = scenario_comeback(state, lc)
        if 'blackout' in SCENARIOS:
            state = scenario_blackout(state, lc)
        if 'iranlike' in SCENARIOS:
            state = scenario_iranlike(state, lc)
        if 'weaknet' in SCENARIOS:
            state = scenario_weaknet(state, lc)
        if 'fallback' in SCENARIOS:
            state = scenario_fallback(state, lc)
        if 'changes' in SCENARIOS:
            state = scenario_changes(state, lc)
        if 'tunnels' in SCENARIOS:
            state = scenario_tunnels(state, lc)
        if 'weakshared' in SCENARIOS:
            state = scenario_weakshared(state, lc)
        if 'mirrors' in SCENARIOS:
            state = scenario_mirrors(state, lc)
        if 'dnsfail' in SCENARIOS:
            state = scenario_dnsfail(state, lc)
        if 'countries' in SCENARIOS:
            state = scenario_countries(state, lc)
    except Exception as e:
        code = 1
        RESULTS['error'] = repr(e)
        log('ERROR', traceback.format_exc())
        screenshot('99-error')
    finally:
        try:
            collect_anr('end of run')
        except Exception as e:
            log('ANR collection at the end failed:', repr(e))
        RESULTS['app_anr'] = APP_ANRS
        for lc in lc_holder:
            lc.close()
            with open(lc.path, 'rb') as src, gzip.open(lc.path + '.gz', 'wb') as dst:
                dst.write(src.read())
            with open(lc.path, 'rb') as src, open(lc.path[:-4] + '-app.txt', 'wb') as dst:
                for raw in src:
                    if re.search(rb'tmessages|tgnet|engine|proxy|AndroidRuntime|FATAL', raw):
                        dst.write(raw)
            os.remove(lc.path)
        RESULTS['finished'] = time.strftime('%Y-%m-%d %H:%M:%S UTC', time.gmtime())
        save_results()
        summary()
    sys.exit(code)


if __name__ == '__main__':
    main()
