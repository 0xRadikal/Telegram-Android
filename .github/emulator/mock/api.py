#!/usr/bin/env python3
"""The API half of the mock Telegram: an account with many chats, for the app on the emulator (no real account, no real server).

mock-telegram (patch_server.py: the engine's own test server) speaks MTProto and asks this program for every API answer. Formats are
those of the app's layer 236 (TLRPC.java, ApiScheme.cpp). What is not known here is answered with 400 MOCK, which the app takes.
Control and record, JSON over HTTP on 127.0.0.1:9501: GET /calls?since=N, GET /health, and GET /once?call=NAME&code=420&error=FLOOD_WAIT_20[&paged=1]
or /once?call=TL_updates_getDifference&too_long=1: the next such call (paged: for chats that are not the first ones) gets that answer, once;
with later=9000 it is ready only after 9 s.
Usage: api.py <out directory> [<number of chats>]        Standard library only."""
import base64
import gzip
import http.server
import json
import os
import random
import socket
import struct
import sys
import threading
import time
import urllib.parse

OUT = sys.argv[1] if len(sys.argv) > 1 else 'out'
CHATS = int(sys.argv[2]) if len(sys.argv) > 2 else 1000
WEIGHT = int(os.environ.get('MOCK_WEIGHT') or 1)     # 2: long last messages, a chat weighs about 960 bytes packed instead of 480
HERE = os.path.dirname(os.path.abspath(__file__))
NAMES = json.load(open(os.path.join(HERE, 'names.json')))
SELF_ID = 5000000001
PINNED = [2, 57, 163, 412, 871]          # places by date: only messages.getPinnedDialogs brings them all early
FOLDERS = os.environ.get('MOCK_FOLDERS') == '1'      # two folders: people, who are rare among the first 400 chats, and bots; with pins from far below
# A message comes in these chats as soon as the app is logged in, before the list of the pinned ones: so it asks for each of them by itself, and that answer is the last (REVIEW R275:
# in the real account two pinned channels lost their places like that, private run p121).
NEWS = [int(x) for x in (os.environ.get('MOCK_NEWS') or '').split(',') if x]
# Chats that show a message which is months older than their place in the list, as the real server has them (round 23: 21 of the first 400 chats of a real account, all
# groups and channels, 35 of 4,426, two of them side by side). The server goes on from the message's date. 110 and 111 are the last ones of the app's second page.
OUT_OF_ORDER = () if os.environ.get('MOCK_ORDER') == 'plain' else (12, 41, 42, 51, 64, 75, 99, 110, 111, 139, 161, 187, 209, 226, 248, 262, 287, 308, 331, 352, 377, 519, 640, 777, 905)
BOT = 2                                  # this chat is a bot with a main mini app: the first one, as it is pinned
START = int(time.time())
# A real page of chats does not pack well: thumbs, hashes, texts of all kinds. This one weighs what they weigh (about 55 KB packed).
JPEG = base64.b64decode('/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA=')
WORDS = ('the train leaves at nine and I will be there with the papers you asked for , see you tomorrow at the usual place '
         'thanks for the photos they are lovely can you call me when you are home').split()

I = lambda n: struct.pack('<i', n - (1 << 32) if n >= 1 << 31 else n)
L = lambda n: struct.pack('<q', n)
C = lambda c: struct.pack('<I', c)
TRUE, FALSE = C(0x997275b5), C(0xbc799737)


def S(x):
    b = x if isinstance(x, bytes) else x.encode()
    h = bytes([len(b)]) if len(b) < 254 else b'\xfe' + struct.pack('<I', len(b))[:3]
    r = h + b
    return r + b'\0' * (-len(r) % 4)


def V(items):
    return C(0x1cb5c415) + I(len(items)) + b''.join(items)


# ------------------------------------------------------------------ the account

def user(uid, first, last='', me=False, bot=False, phone=None, photo=None):
    flags, flags2 = 1 | 2 | (4 if last else 0) | (16 if phone else 0) | (0 if bot else 64) | (32 if photo else 0), 0
    if me:
        flags |= 1 << 10
    if bot:
        flags |= 1 << 14
        flags2 |= 1 << 13                # bot_has_main_app
    r = C(0xB1B8CC83) + I(flags) + I(flags2) + L(uid) + L(uid * 7919 % (1 << 62)) + S(first)
    if last:
        r += S(last)
    if phone:
        r += S(phone)
    if photo:
        r += C(0x82d1f706) + I(2) + L(uid) + S(photo) + I(2)     # userProfilePhoto with its stripped thumb, as real ones have
    if not bot:
        r += C(0x7b197dc8) + I(0)        # userStatusRecently
    if bot:
        r += I(1)                        # bot_info_version
    return r


PEER = lambda uid: C(0x59511722) + L(uid)
rnd = random.Random(236)
chats = []
for i in range(CHATS):
    at, late = START - 60 - i * 1800, i in OUT_OF_ORDER          # its place in the list, and whether its message is older than that
    chats.append({'i': i, 'uid': 6000000000 + i, 'name': 'Chat %04d' % i, 'at': at, 'date': at - (90 + i % 60) * 86400 if late else at, 'msg': 1000000 - i * 3 if late else 2000000 - i * 3, 'pinned': i in PINNED,
                  'text': ' '.join(rnd.choice(WORDS) for _ in range(rnd.randint(3, 25))) + ' ' + base64.b64encode(rnd.randbytes(rnd.randint(20, 260) + 480 * (WEIGHT - 1))).decode(),
                  'thumb': rnd.randbytes(rnd.randint(180, 320)), 'unread': rnd.choice([0, 0, 0, 1, 4])})


chats[BOT]['unread'] = 0                 # the counter has the place of the button that opens the app
rnd = random.Random(23)
for c in chats:
    c['bot'] = c['i'] == BOT or FOLDERS and c['i'] not in PINNED and rnd.random() > (.08 if c['i'] < 400 else .75)
people, bots = [[c for c in chats if c['bot'] == b and c['i'] != BOT] for b in (False, True)]
deep = [c for c in people if c['i'] >= 300]
FILTERS = [{'id': 2, 'title': 'People', 'flags': 3, 'pins': [deep[k * len(deep) // 9] for k in (5, 2, 7, 1)] + [chats[412]] + [deep[k * len(deep) // 9] for k in (8, 3, 6, 4)] + [chats[57]], 'include': [bots[k * len(bots) // 22] for k in range(1, 21)]},
           {'id': 3, 'title': 'Bots', 'flags': 16, 'pins': [bots[k * len(bots) // 41] for k in range(40, 0, -1)], 'include': []}] if FOLDERS else []


for i in NEWS:
    chats[i].update(msg=3000000 + i, date=START)


def a_user(c):
    return user(c['uid'], 'Mini App Bot' if c['i'] == BOT else c['name'], bot=c['bot'], photo=c['thumb'])


def message(c):
    return C(0x7600b9d3) + I(1 << 8) + I(0) + I(c['msg']) + PEER(c['uid']) + PEER(c['uid']) + I(c['date']) + S(c['text'])


def dialog(c):
    return (C(0xFC89F7F3) + I(4 if c['pinned'] else 0) + PEER(c['uid']) + I(c['msg']) + I(c['msg'] - c['unread']) + I(c['msg']) + I(c['unread'])
            + I(0) + I(0) + I(0) + C(0x99622c0c) + I(0))


def news():
    """The update that brings those messages, as the test server is to send it."""
    return (C(0x74ae4240) + V([C(0x1f2b0afd) + message(chats[i]) + I(101 + k) + I(1) for k, i in enumerate(NEWS)]) + V([a_user(chats[i]) for i in NEWS]) + V([]) + I(START) + I(0))


def state():
    return C(0xa56c2a3e) + I(100) + I(0) + I(int(time.time())) + I(1) + I(sum(c['unread'] for c in chats))


def dialogs(offset_date, offset_id, limit, exclude_pinned):
    rows = [c for c in chats if not (exclude_pinned and c['pinned'])]
    if offset_date or offset_id:
        rows = [c for c in rows if (c['at'], c['msg']) < (offset_date or 1 << 31, offset_id or 1 << 31)]
    page = rows[:min(limit, 100)]
    body = V([dialog(c) for c in page]) + V([message(c) for c in page]) + V([]) + V([a_user(c) for c in page])
    if len(rows) > len(page) or offset_date:
        return C(0xd1747044) + I(0) + I(CHATS) + body, len(page)
    return C(0x2dfdd993) + I(0) + body, len(page)


def config():
    now = int(time.time())
    option = lambda dc, ip, flags=0: C(0x18b7a10d) + I(flags) + I(dc) + S(ip) + I(443)
    options = [option(1, '149.154.175.53'), option(2, '149.154.167.51'), option(2, '149.154.167.151', 2), option(3, '149.154.175.100'),
               option(4, '149.154.167.91'), option(4, '149.154.165.111', 2), option(5, '91.108.56.130')]
    return (C(0xcc1a241e) + I(0) + I(now) + I(now + 3600) + FALSE + I(2) + V(options) + S('apv3.stel.com')
            + b''.join(I(n) for n in (200, 200000, 100, 210000, 5000, 30000, 300000, 30000, 1500, 60000, 2, 172800, 172800, 172800, 2419200, 200, 604800))
            + b''.join(I(n) for n in (20000, 90000, 30000, 10000)) + S('https://t.me/') + I(1024) + I(4096) + I(4))


class Mock(Exception):
    pass


class Once(Exception):
    """An error that was asked for (/once)."""


once = []
late = {}    # the page that was ordered to be late: tgnet's own connection asks for it a second time, less than a second later


def take(name, paged=False):
    """The answer that somebody has ordered for this call, or None."""
    for o in once:
        if o['call'] == name and (paged or not o.get('paged')):
            once.remove(o)
            if o.get('error'):
                raise Once(int(o.get('code', 420)), o['error'])
            return o
    return None


def answer(name, body):
    """(the answer or None for an error, what to note)"""
    p = [0]

    def i32():
        p[0] += 4
        return struct.unpack('<i', body[p[0] - 4:p[0]])[0]
    if name == 'TL_help_getConfig':
        return config(), None
    if name == 'TL_help_getAppConfig':
        return C(0x7cde641d), None
    if name == 'TL_messages_getDialogs':
        flags = i32()
        folder = i32() if flags & 2 else 0
        offset_date, offset_id = i32(), i32()
        peer = struct.unpack('<I', body[p[0]:p[0] + 4])[0]
        p[0] += {0x7f3b18ea: 4, 0x7da07ec9: 4, 0x35a95cb9: 12, 0xdde8a54c: 20, 0x27bcbbfc: 20}.get(peer, 4)
        limit = i32()
        ordered = take(name, paged=offset_id != 0) or (late if offset_id and late.get('offset_id') == offset_id and time.time() < late['until'] else {})
        if 'later' in ordered:
            late.update(offset_id=offset_id, later=ordered['later'], until=time.time() + 3)
        if folder == 1:
            return C(0x2dfdd993) + I(0) + V([]) + V([]) + V([]) + V([]), {'folder': 1}
        r, n = dialogs(offset_date, offset_id, limit, bool(flags & 1))
        return r, {'offset_date': offset_date, 'offset_id': offset_id, 'limit': limit, 'rows': n, **({'later': int(ordered['later'])} if 'later' in ordered else {})}
    if name == 'TL_messages_getPinnedDialogs':
        rows = [c for c in chats if c['pinned']] if i32() == 0 else []
        return (C(0xa749f3e5) + I(0) + V([dialog(c) for c in rows]) + V([message(c) for c in rows]) + V([]) + V([a_user(c) for c in rows]) + state(),
                {'rows': len(rows), **({'later': 1500 if NEWS else 400} if FOLDERS else {})})             # after the folders, before their pinned chats: then those took the places of these (REVIEW R275)
    if name == 'TL_messages_getDialogFilters':
        peer = lambda c: C(0xdde8a54c) + L(c['uid']) + L(c['uid'] * 7919 % (1 << 62))
        return C(0x2ad93719) + I(0) + V(([C(0x363293ae)] if FILTERS else []) + [C(0xaa472651) + I(f['flags']) + I(f['id']) + C(0x751f3146) + S(f['title']) + V([])
                                         + V([peer(c) for c in f['pins']]) + V([peer(c) for c in f['include']]) + V([]) for f in FILTERS]), None
    if name in ('TL_messages_getPeerDialogs', 'TL_users_getUsers'):
        body = body[4:]                  # the vector's own number
        n, uids = i32(), []
        for _ in range(n):               # inputDialogPeer with an inputPeerUser, or an inputUser; the user themself has no number in it
            p[0] += 4 if name.endswith('Dialogs') else 0
            kind = i32() & 0xffffffff
            if kind in (0x7da07ec9, 0xf7c1b13f):        # inputPeerSelf, inputUserSelf
                continue
            uids.append(struct.unpack('<q', body[p[0]:p[0] + 8])[0])
            p[0] += 16
        rows = [chats[u - 6000000000] for u in uids if 0 <= u - 6000000000 < CHATS]
        if name == 'TL_users_getUsers':
            return V([a_user(c) for c in rows]), {'rows': len(rows)}
        return (C(0xa749f3e5) + I(0) + V([dialog(c) for c in rows]) + V([message(c) for c in rows]) + V([]) + V([a_user(c) for c in rows]) + state(), {'rows': len(rows), **({'later': 4000} if NEWS and any(c['i'] in NEWS for c in rows) else {'later': 1500} if FOLDERS and n > 1 else {})})
    if name == 'TL_upload_getFile':      # an avatar, 8 KB
        return C(0x096a18d5) + C(0x7efe0e) + I(START) + S(JPEG + random.randbytes(8192 - len(JPEG))), None
    if name == 'TL_updates_getState':
        return state(), None
    if name == 'TL_updates_getDifference':
        ordered = take(name)
        if ordered:
            return C(0x4afe8f6d) + I(100), {'too_long': True, 'later': int(ordered.get('later', 0))}
        return C(0x5d75a138) + I(int(time.time())) + I(1), None
    if name == 'TL_contacts_getContacts':
        return C(0xeae87e42) + V([]) + I(0) + V([]), None
    if name == 'TL_help_getNearestDc':   # the app asks for it over Telegram's own connection while the proxy in use is checked (REVIEW R264)
        return C(0x8e1a1775) + S('DE') + I(2) + I(2), None
    if name in ('TL_account.updateStatus', 'TL_account.registerDevice', 'TL_messages_readHistory'):
        return TRUE, None
    if name in ('TL_messages_requestMainWebView', 'TL_messages_requestWebView', 'TL_messages_requestAppWebView'):
        url = os.environ.get('MINI_APP_URL', 'http://203.0.113.50:8080/app.html')
        return C(0x4d22ff98) + I(0) + S(url + '#tgWebAppData=user%3D%257B%257D&tgWebAppVersion=9.5&tgWebAppPlatform=android&tgWebAppThemeParams=%7B%7D'), {'url': url}
    raise Mock()


# ------------------------------------------------------------------ the wire to mock-telegram, the record, the control

calls = []
lock = threading.Lock()


def note(d):
    with lock:
        d['n'] = len(calls)
        calls.append(d)
        with open(os.path.join(OUT, 'calls.jsonl'), 'a') as f:
            f.write(json.dumps(d) + '\n')


def exactly(s, n):
    b = b''
    while len(b) < n:
        x = s.recv(n - len(b))
        if not x:
            raise EOFError
        b += x
    return b


def serve(s):
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    while True:
        size = struct.unpack('<I', exactly(s, 4))[0]
        f = exactly(s, size)
        dc, key, constructor = struct.unpack('<iQI', f[:16])
        name = NAMES.get('%08x' % constructor, '%08x' % constructor)
        rec = {'t': int(time.time() * 1000), 'call': name, 'key': '%016x' % key}
        try:
            r, extra = answer(name, f[16:])
            kind = 0
            if len(r) > 512:
                z = gzip.compress(r, 6)
                r = C(0x3072cfa1) + S(z)
            rec['bytes'] = len(r)
            if extra:
                rec.update(extra)
                if extra.get('later'):
                    r, kind = struct.pack('<I', extra['later']) + r, 3
        except Mock:
            r, kind = I(400) + b'MOCK', 1
            rec['error'] = 'MOCK'
        except Once as e:
            r, kind = I(e.args[0]) + e.args[1].encode(), 1
            rec['error'] = e.args[1]
        except Exception as e:  # noqa: BLE001 - the server must go on
            r, kind = I(500) + b'MOCK_FAILED', 1
            rec['error'] = type(e).__name__ + ': ' + str(e)[:120]
        note(rec)
        s.sendall(struct.pack('<IB', len(r), kind) + r)


class Control(http.server.BaseHTTPRequestHandler):
    def do_GET(self):  # noqa: N802
        u = urllib.parse.urlsplit(self.path)
        q = urllib.parse.parse_qs(u.query)
        if u.path == '/once':
            once.append({k: v[0] for k, v in q.items()})
        with lock:
            body = calls[int(q.get('since', ['0'])[0]):] if u.path == '/calls' else {'ok': True, 'chats': CHATS, 'calls': len(calls)}
            if u.path == '/folders':     # by their places in the list
                body = [{'id': f['id'], 'title': f['title'], 'pins': [c['i'] for c in f['pins']], 'members': sorted({c['i'] for c in (people if f['id'] == 2 else bots) + f['include'] + f['pins']} | ({BOT} if f['id'] == 3 else set()))} for f in FILTERS]
        b = json.dumps(body).encode()
        self.send_response(200)
        self.send_header('Content-Length', str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def log_message(self, *a):
        pass


def self_prefs():
    """shared_prefs/userconfing.xml of an app that is logged in to this account."""
    me = base64.b64encode(user(SELF_ID, 'Lab', 'Account', me=True, phone='99900000001')).decode()
    return ('<?xml version=\'1.0\' encoding=\'utf-8\' standalone=\'yes\' ?>\n<map>\n    <string name="user">%s</string>\n'
            '    <int name="selectedAccount" value="0" />\n    <int name="loginTime" value="%d" />\n    <boolean name="syncContacts" value="false" />\n'
            '    <int name="6migrateOffsetId" value="-1" />\n    <boolean name="hasValidDialogLoadIds" value="true" />\n</map>\n') % (me, START)


if __name__ == '__main__':
    if len(sys.argv) > 1 and sys.argv[1] == 'prefs':
        print(self_prefs(), end='')
        sys.exit(0)
    if len(sys.argv) > 1 and sys.argv[1] == 'news':
        print(news().hex(), end='')
        sys.exit(0)
    os.makedirs(OUT, exist_ok=True)
    threading.Thread(target=http.server.ThreadingHTTPServer(('127.0.0.1', 9501), Control).serve_forever, daemon=True).start()
    l = socket.create_server(('127.0.0.1', 9500))
    print('api: %d chats' % CHATS, flush=True)
    while True:
        c, _ = l.accept()
        try:
            serve(c)
        except (EOFError, OSError) as e:
            print('api: mock-telegram went:', e, flush=True)
