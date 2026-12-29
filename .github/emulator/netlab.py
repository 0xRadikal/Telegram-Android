#!/usr/bin/env python3
"""Network lab for the Proxy Lists emulator tests: the emulator reaches the internet only through this program.

The emulator starts with -http-proxy http://127.0.0.1:18118 ("Makes all TCP connections through a specified
HTTP/HTTPS proxy", Android emulator command-line docs) and -dns-server 127.0.0.2. Its proxy code sends CONNECT ip:port
for every port but 80, and rewritten HTTP requests (absolute URIs) for port 80 (qemu proxy/proxy_http.c). Each
connection is matched against the current profile, which decides what the app sees:

  direct      the runner's own path to the destination
  egress      the same, through a V2Ray config of another country (Xray SOCKS inbounds on 127.0.0.1:20001...)
  refuse      the CONNECT is answered 403: the emulator reports the connection as refused
  hang        the CONNECT is never answered (until the guest gives up, at most hang_s seconds)
  blackhole   the CONNECT is accepted, the client's bytes are read and dropped, nothing ever comes back

and, on a path that carries data: delay_ms/jitter_ms per chunk (order kept), bps (both directions), stall_after (bytes
from the client: after them nothing more passes either way, the sockets stay open), reset_after (then both sides are
reset), stop_down {bytes, how} (so many bytes from the server, then silent or reset: a filter that lets a connection carry
only so much), syn_ms (the port opens so much later, as when its first packets are lost), silent_of [n, m] (of every m connections of the rule the
first n are open and silent), at_most n (so many connections at once, more are silent), lag {from_s, to_s, ms, rate} (what comes from the server while the connection is that old arrives later and later, `rate` seconds more for every
second, up to `ms`: a queue that fills), to [host, port] (the connection goes there instead: a mock server), trickle (after `after_down` bytes from the server, `bytes` every `every_s` seconds), die_after_s.

Rules can match the destination at CONNECT time (cidr, ports, hosts) or its first bytes (sni, proto: tls/opaque/http),
which needs the connection accepted first, as a DPI box sees it. A catch-all rule can spread destinations over several
behaviours by a stable hash (buckets). A global flap takes the network down and up on a schedule.

A small DNS server (UDP 127.0.0.2:53) can pass, answer NXDOMAIN, poison (`ip`: an A record of its choice, or several), drop or delay.

Control API, JSON over HTTP on 127.0.0.1:18119: GET /health, GET|POST /profile, GET /log?since=N, GET /dns?since=N,
POST /kill, POST /freeze[?host=H], POST /egress, POST /egress/probe. Every connection is logged (destination, SNI, rule, action, bytes, times,
how it ended), so a test can tell what the network did from what the app did.

Standard library only. Python 3.10+. Root only for the DNS port.
"""
import argparse
import asyncio
import hashlib
import ipaddress
import json
import os
import random
import re
import socket
import ssl
import struct
import subprocess
import threading
import time
import traceback
import urllib.parse

# core.telegram.org/resources/cidr.txt, fetched 2026-12-21.
TELEGRAM_CIDRS = ['91.108.56.0/22', '91.108.4.0/22', '91.108.8.0/22', '91.108.16.0/22', '91.108.12.0/22',
                  '149.154.160.0/20', '91.105.192.0/23', '91.108.20.0/22', '185.76.151.0/24', '2001:b28:f23d::/48',
                  '2001:b28:f23f::/48', '2001:67c:4e8::/48', '2001:b28:f23c::/48', '2a0a:f280::/32']
DATA_ACTIONS = ('direct', 'egress', 'blackhole')
MAX_LOG = 20000


def now_ms():
    return int(time.time() * 1000)


def log_line(out_dir, name, obj):
    try:
        with open(os.path.join(out_dir, name), 'a', encoding='utf-8') as f:
            f.write(json.dumps(obj, ensure_ascii=False) + '\n')
    except OSError:
        pass


# ---------------------------------------------------------------- first bytes: TLS ClientHello SNI, protocol class

def parse_sni(data):
    """The server_name of a TLS ClientHello at the start of data, or None."""
    try:
        if len(data) < 5 or data[0] != 0x16 or data[1] != 0x03:
            return None
        rec_len = struct.unpack('>H', data[3:5])[0]
        body = data[5:5 + rec_len]
        if len(body) < 4 or body[0] != 0x01:
            return None
        p = 4 + 2 + 32                                   # handshake header, version, random
        sid_len = body[p]
        p += 1 + sid_len
        cs_len = struct.unpack('>H', body[p:p + 2])[0]
        p += 2 + cs_len
        cm_len = body[p]
        p += 1 + cm_len
        ext_total = struct.unpack('>H', body[p:p + 2])[0]
        p += 2
        end = min(len(body), p + ext_total)
        while p + 4 <= end:
            etype, elen = struct.unpack('>HH', body[p:p + 4])
            p += 4
            if etype == 0 and p + 5 <= end:              # server_name
                list_len = struct.unpack('>H', body[p:p + 2])[0]
                q = p + 2
                while q + 3 <= p + 2 + list_len:
                    ntype = body[q]
                    nlen = struct.unpack('>H', body[q + 1:q + 3])[0]
                    if ntype == 0:
                        return body[q + 3:q + 3 + nlen].decode('ascii', 'replace').lower()
                    q += 3 + nlen
                return None
            p += elen
    except (IndexError, struct.error):
        return None
    return None


def classify(data):
    if not data:
        return 'none'
    if data[0] == 0x16 and len(data) > 1 and data[1] == 0x03:
        return 'tls'
    if re.match(rb'^(GET|POST|HEAD|PUT|OPTIONS|DELETE|PATCH) ', data):
        return 'http'
    return 'opaque'


# ---------------------------------------------------------------- profiles

class SharedLink:
    """One direction of a slow link that every connection shares, as on EDGE or GPRS (round 20: `bps` limits each
    connection alone, so 12 checks at once each got the whole rate). Bytes leave in the order they arrive, in small
    pieces so connections take turns, at `bps` bytes per second."""
    PIECE = 512

    def __init__(self, bps):
        self.bps = float(bps)
        self.free_at = 0.0

    async def send(self, writer, data, rec, key):
        for i in range(0, len(data), self.PIECE):
            piece = data[i:i + self.PIECE]
            now = time.monotonic()
            self.free_at = max(now, self.free_at) + len(piece) / self.bps
            if self.free_at > now:
                await asyncio.sleep(self.free_at - now)
            writer.write(piece)
            await writer.drain()
            rec[key] += len(piece)


class Profile:
    def __init__(self, d):
        self.raw = d
        self.name = d.get('name', 'default')
        self.default = d.get('default') or {'action': 'direct'}
        self.rules = [self._compile(r) for r in d.get('rules', [])]
        self.dns = [(re.compile(x['name'], re.I), x) for x in d.get('dns', [])]
        self.flap = d.get('flap')
        self.flap_t0 = time.monotonic()
        # {"down_bps": N, "up_bps": M}: the whole device's link, shared by every connection of this profile.
        self.shared = {k: SharedLink(v) for k, v in (d.get('shared') or {}).items() if k in ('down_bps', 'up_bps') and v}

    @staticmethod
    def _compile(r):
        c = dict(r)
        nets = []
        for x in r.get('cidr', []):
            for y in (TELEGRAM_CIDRS if x == 'telegram' else [x]):
                nets.append(ipaddress.ip_network(y, strict=False))
        c['_nets'] = nets
        c['_sni'] = [re.compile(x, re.I) for x in r.get('sni', [])]
        c['_needs_payload'] = bool(r.get('sni') or r.get('proto'))
        return c

    def flap_down(self):
        if not self.flap:
            return False
        up, down = float(self.flap['up_s']), float(self.flap['down_s'])
        return (time.monotonic() - self.flap_t0) % (up + down) >= up

    @staticmethod
    def _matches(r, info, have_payload):
        if r['_nets']:
            try:
                ip = ipaddress.ip_address(info['host'])
            except ValueError:
                return False
            if not any(ip in n for n in r['_nets']):
                return False
        if r.get('ports') and info['port'] not in r['ports']:
            return False
        if r.get('hosts') and info['host'] not in r['hosts']:
            return False
        if r['_sni']:
            if not have_payload or not info.get('sni') or not any(p.fullmatch(info['sni']) for p in r['_sni']):
                return False
        if r.get('proto') and (not have_payload or info.get('proto') != r['proto']):
            return False
        return True

    def decide(self, info, have_payload):
        """The rule for a connection: (rule, action spec). ('pending', None) when a rule needs the first bytes."""
        for r in self.rules:
            if r['_needs_payload'] and not have_payload:
                # Its destination part may match: the answer depends on the first bytes.
                probe = dict(r, _sni=[], proto=None)
                if self._matches(probe, info, True):
                    return 'pending', None
                continue
            if self._matches(r, info, have_payload):
                return r.get('id', '?'), self._spec(r, info)
        return 'default', dict(self.default)

    @staticmethod
    def _spec(r, info):
        b = r.get('buckets')
        if not b:
            return {k: v for k, v in r.items() if not k.startswith('_') and k not in ('cidr', 'ports', 'hosts', 'sni', 'proto', 'id')}
        key = (b.get('seed', '') + '|' + info['host'] + ':' + str(info['port'])).encode()
        h = int.from_bytes(hashlib.sha256(key).digest()[:8], 'big')
        total = sum(x['weight'] for x in b['spread'])
        pick = h % total
        for x in b['spread']:
            if pick < x['weight']:
                spec = {k: v for k, v in x.items() if k != 'weight'}
                spec['bucket'] = x.get('label', spec.get('action'))
                return spec
            pick -= x['weight']
        return {'action': 'direct'}


# ---------------------------------------------------------------- the lab

class Lab:
    def __init__(self, args):
        self.args = args
        self.out = args.out
        os.makedirs(self.out, exist_ok=True)
        self.profile = Profile({'name': 'default'})
        self.conns = []           # finished and active records, in order
        self.active = {}          # id -> (record, list of transports)
        self.states = {}          # id -> the state its two pipes share, while bytes pass
        self.next_id = 1
        self.seen, self.open_now = {}, {}   # rule -> connections so far, and those open now (silent_of, at_most)
        self.dns_log = []
        self.egress = {}          # name -> {'port', 'link', 'outbound'|None, 'error'|None}
        self.xray = None
        self.lock = threading.Lock()

    # ------------------------------------------------------------ proxy

    async def handle(self, reader, writer):
        cid = self.next_id
        self.next_id += 1
        rec = {'id': cid, 't0': now_ms(), 'host': None, 'port': None, 'sni': None, 'proto': None, 'kind': None,
               'rule': None, 'action': None, 'up': 0, 'down': 0, 'first_down_ms': None, 'end': None, 'dur_ms': None}
        transports = [writer.transport]
        self.active[cid] = (rec, transports)
        self.conns.append(rec)
        if len(self.conns) > MAX_LOG:
            del self.conns[:len(self.conns) - MAX_LOG]
        try:
            await self._serve(rec, reader, writer, transports)
        except Exception as e:  # noqa: BLE001 - a lab must never die on one connection
            rec['end'] = rec['end'] or 'error:' + type(e).__name__ + ':' + str(e)[:120]
        finally:
            rec['dur_ms'] = now_ms() - rec['t0']
            self.active.pop(cid, None)
            if '_counted' in rec:
                self.open_now[rec.pop('_counted')] -= 1
            for t in transports:
                try:
                    t.close()
                except Exception:  # noqa: BLE001
                    pass
            log_line(self.out, 'conns.jsonl', rec)

    async def _serve(self, rec, reader, writer, transports):
        try:
            head = await asyncio.wait_for(reader.readuntil(b'\r\n\r\n'), 30)
        except Exception:  # noqa: BLE001
            rec['end'] = 'no_request'
            return
        first_line = head.split(b'\r\n', 1)[0].decode('latin-1', 'replace')
        parts = first_line.split(' ')
        if len(parts) < 3:
            rec['end'] = 'bad_request'
            return
        method, target = parts[0], parts[1]
        pre = b''  # bytes to send upstream first (a rewritten HTTP request)
        if method == 'CONNECT':
            rec['kind'] = 'connect'
            host, _, port = target.rpartition(':')
            host = host.strip('[]')
            port = int(port)
        else:
            rec['kind'] = 'http'
            u = urllib.parse.urlsplit(target)
            host, port = u.hostname or '', u.port or 80
            path = (u.path or '/') + ('?' + u.query if u.query else '')
            lines = head.split(b'\r\n')
            lines[0] = ('%s %s %s' % (method, path, parts[2])).encode('latin-1')
            lines = [l for l in lines if not l.lower().startswith(b'proxy-connection:')]
            pre = b'\r\n'.join(lines)
        rec['host'], rec['port'] = host, port
        info = {'host': host, 'port': port}
        prof = self.profile
        if prof.flap_down():
            rec['rule'], rec['action'] = 'flap', 'refuse'
            await self._refuse(writer, rec)
            return
        rule, spec = prof.decide(info, False)
        if spec is not None and prof.shared:
            spec = dict(spec, _shared_up=prof.shared.get('up_bps'), _shared_down=prof.shared.get('down_bps'))
        if rule != 'pending' and spec['action'] in ('refuse', 'hang'):
            rec['rule'], rec['action'] = rule, spec['action']
            if spec.get('bucket'):
                # Blocked by address: the record says which behaviour, or a check of the app's verdicts sees no evidence
                # for these at all (run 50843164384 counted 23 of them as "unseen").
                rec['bucket'] = spec['bucket']
            if spec['action'] == 'refuse':
                await self._refuse(writer, rec)
            else:
                await self._hang(reader, rec, float(spec.get('hang_s', 600)))
            return
        if rule != 'pending' and spec.get('syn_ms'):      # the first packets are lost: the port opens so much later
            await asyncio.sleep(float(spec['syn_ms']) / 1000)
        if method == 'CONNECT':
            writer.write(b'HTTP/1.1 200 Connection established\r\n\r\n')
            await writer.drain()
            try:
                first = await asyncio.wait_for(reader.read(65536), 3)
            except asyncio.TimeoutError:
                first = b''
        else:
            first = pre   # a body that came with the head is still in the reader: the pipe reads it next
        rec['sni'], rec['proto'] = parse_sni(first), classify(first)
        info.update(sni=rec['sni'], proto=rec['proto'])
        late = False
        if rule == 'pending':
            rule, spec = prof.decide(info, True)
            if spec['action'] in ('refuse', 'hang'):
                late = True
                spec = dict(spec, action='blackhole' if spec['action'] == 'hang' else 'reset_now')
            if prof.shared:
                spec = dict(spec, _shared_up=prof.shared.get('up_bps'), _shared_down=prof.shared.get('down_bps'))
        rec['rule'], rec['action'], rec['late'] = rule, spec['action'], late
        if spec.get('bucket'):
            rec['bucket'] = spec['bucket']
        if spec['action'] == 'reset_now':
            rec['end'] = 'reset'
            self._reset(writer.transport)
            return
        if spec.get('silent_of'):                        # [n, m]: of every m connections of this rule the first n are open and silent
            k = self.seen[rule] = self.seen.get(rule, 0) + 1
            if (k - 1) % int(spec['silent_of'][1]) < int(spec['silent_of'][0]):
                spec = dict(spec, action='blackhole')
                rec['action'] = 'blackhole'
        if spec.get('at_most'):                          # so many connections at once, the others are silent
            if self.open_now.get(rule, 0) >= int(spec['at_most']):
                spec = dict(spec, action='blackhole')
                rec['action'] = 'blackhole'
            else:
                self.open_now[rule] = self.open_now.get(rule, 0) + 1
                rec['_counted'] = rule
        if spec['action'] == 'blackhole':
            await self._drain_until_eof(reader, rec, 'blackhole_eof')
            return
        target_host = '127.0.0.1' if host == '10.0.2.2' else host
        if spec.get('to'):
            target_host, port = spec['to'][0], int(spec['to'][1])
        delay = float(spec.get('connect_delay_ms', 0)) / 1000
        if delay:
            await asyncio.sleep(delay)
        try:
            if spec['action'] == 'egress':
                name = spec['egress']
                eg = self.egress.get(name)
                if not eg or eg.get('error'):
                    raise OSError('egress %s not ready' % name)
                rec['egress'] = name
                up_r, up_w = await asyncio.wait_for(self._socks_connect(eg['port'], target_host, port), 20)
            else:
                up_r, up_w = await asyncio.wait_for(asyncio.open_connection(target_host, port), 15)
        except Exception as e:  # noqa: BLE001
            rec['end'] = 'upstream_fail:' + type(e).__name__ + ':' + str(e)[:80]
            self._reset(writer.transport)
            return
        transports.append(up_w.transport)
        state = {'stalled': False, 'done': False}
        if isinstance((spec.get('stop_down') or {}).get('bytes'), list):   # [least, most]: each connection its own, as at Iran's border
            spec = {**spec, 'stop_down': {**spec['stop_down'], 'bytes': random.randint(*spec['stop_down']['bytes'])}}
            rec['stop_at'] = spec['stop_down']['bytes']
        if spec.get('count'):                    # Iran, measured 2026-12-28: so many packets from the client, pure ACKs included, then silence
            state['left'] = random.randint(*spec['count']['packets']); rec['count_at'] = state['left']
        if spec.get('die_after_s'):
            d = spec['die_after_s']   # seconds, or [min, max]: a random time for each connection
            d = random.uniform(float(d[0]), float(d[1])) if isinstance(d, list) else float(d)
            rec['die_after_s'] = round(d, 1)
            asyncio.get_running_loop().call_later(d, self._die, rec, transports, state)
        self.states[rec['id']] = state
        try:
            await asyncio.gather(
                self._pipe(reader, up_w, first, rec, spec, state, transports, upward=True),
                self._pipe(up_r, writer, b'', rec, spec, state, transports, upward=False))
        finally:
            self.states.pop(rec['id'], None)
        if not rec['end']:
            rec['end'] = 'closed'

    async def _refuse(self, writer, rec):
        writer.write(b'HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n')
        try:
            await writer.drain()
        except Exception:  # noqa: BLE001
            pass
        rec['end'] = 'refused'

    async def _hang(self, reader, rec, limit):
        try:
            await asyncio.wait_for(reader.read(), limit)   # the guest gives up: EOF
            rec['end'] = 'hang_client_gone'
        except asyncio.TimeoutError:
            rec['end'] = 'hang_timeout'

    async def _drain_until_eof(self, reader, rec, end):
        while True:
            data = await reader.read(65536)
            if not data:
                break
            rec['up'] += len(data)
        rec['end'] = end

    @staticmethod
    def _reset(transport):
        try:
            sock = transport.get_extra_info('socket')
            if sock is not None:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack('ii', 1, 0))
        except OSError:
            pass
        transport.abort()

    def _die(self, rec, transports, state):
        if state['done']:
            return
        rec['end'] = rec['end'] or 'died'
        for t in transports:
            self._reset(t)

    async def _pipe(self, reader, writer, first, rec, spec, state, transports, upward):
        delay = float(spec.get('delay_ms', 0)) / 1000
        jitter = float(spec.get('jitter_ms', 0)) / 1000
        bps = float(spec.get('bps', 0))
        stall_after = spec.get('stall_after')
        reset_after = spec.get('reset_after')
        trickle = spec.get('trickle') if not upward else None
        stop = spec.get('stop_down') if not upward else None
        link = spec.get('_shared_up' if upward else '_shared_down')
        last_due = 0.0
        key = 'up' if upward else 'down'
        pending = first
        client_end = None   # upward only: how the app's side ended (eof, reset), noted when it happens (R182)
        lag = spec.get('lag') if not upward else None
        opened = time.monotonic()
        ahead = asyncio.Queue(maxsize=256) if 'left' in state or lag else None   # behind the counting filter: each read by itself, with the time it came
        def count(data):                         # one packet for what the client sends, one ACK for every two full segments it gets
            if 'left' not in state: return True
            state['left'] -= 1 if upward else max(1, -(-len(data) // 2800))
            return state['left'] >= 0
        # What the client acknowledges is what has reached it. On a slow line that is not yet what the server has sent: counted when read, a connection ended after 10 KB of
        # the 100 that it had room for (private runs p74 to p76, p81).
        on_arrival = link is not None and not upward and 'left' in state
        async def read_ahead():
            try:
                while True:
                    data = await reader.read(16384); passed = count(data) if data and not on_arrival else True
                    await ahead.put((data, time.monotonic(), passed, None))
                    if not data: return
            except (ConnectionError, OSError) as e: await ahead.put((b'', time.monotonic(), True, e))
        task = asyncio.create_task(read_ahead()) if ahead is not None else None
        try:
            while True:
                if state.get('client_gone') and not upward:
                    break   # nothing more reaches a client that has closed: a trickle stops here, not 8 s later
                came, passed = None, True
                if pending:
                    data, pending = pending, b''
                    if ahead is not None: passed = count(data)
                elif ahead is not None:
                    data, came, passed, error = await ahead.get()
                    if error is not None:
                        client_end = 'reset' if upward else None
                        raise error
                else:
                    try:
                        data = await reader.read(16384)
                    except (ConnectionError, OSError):
                        client_end = 'reset' if upward else None
                        raise
                if not data:
                    client_end = 'eof' if upward else None
                    break
                if state['stalled']:
                    continue  # read and drop: nothing passes after a stall
                if not upward and rec['first_down_ms'] is None:
                    rec['first_down_ms'] = now_ms() - rec['t0']
                if upward and (stall_after is not None or reset_after is not None):
                    limit = stall_after if stall_after is not None else reset_after
                    if rec['up'] + len(data) >= limit:
                        rec['up'] += len(data)
                        writer.write(data)
                        try:
                            await writer.drain()
                        except Exception:  # noqa: BLE001
                            pass
                        if reset_after is not None and stall_after is None:
                            rec['end'] = 'reset_after'
                            for t in transports:
                                self._reset(t)
                            return
                        state['stalled'] = True
                        rec['end'] = 'stalled'
                        continue
                if not passed:
                    if not state['stalled']: rec['cut_ms'] = now_ms() - rec['t0']   # from here on nothing passes: what is left of dur_ms is the silence
                    state['stalled'] = True; rec['end'] = 'count'
                    continue
                if stop and rec['down'] + len(data) >= int(stop['bytes']):
                    data = data[:max(0, int(stop['bytes']) - rec['down'])]
                    writer.write(data)
                    await writer.drain()
                    rec['down'] += len(data)
                    rec['end'] = 'stop_down'; rec['cut_ms'] = now_ms() - rec['t0']
                    if stop.get('how') == 'reset':
                        for t in transports:
                            self._reset(t)
                        return
                    state['stalled'] = True
                    continue
                if delay or jitter or lag:
                    came = came or time.monotonic()
                    late = min(lag['ms'] / 1000, (came - opened - lag['from_s']) * lag['rate']) if lag and lag['from_s'] <= came - opened < lag['to_s'] else 0
                    due = came + delay + late + (random.uniform(-jitter, jitter) if jitter else 0)
                    due = max(due, last_due)
                    last_due = due
                    wait = due - time.monotonic()
                    if wait > 0:
                        await asyncio.sleep(wait)
                    if state['stalled']:
                        continue   # frozen while this was on its way
                if trickle and rec['down'] >= int(trickle.get('after_down', 0)):
                    step, every = int(trickle.get('bytes', 100)), float(trickle.get('every_s', 5))
                    for i in range(0, len(data), step):
                        if state['stalled'] or state.get('client_gone'):
                            break
                        writer.write(data[i:i + step])
                        await writer.drain()
                        rec[key] += len(data[i:i + step])
                        await asyncio.sleep(every)
                    continue
                if on_arrival:
                    for i in range(0, len(data), 2800):
                        if state['stalled']:
                            break
                        await link.send(writer, data[i:i + 2800], rec, key)
                        if not count(data[i:i + 2800]) and not state['stalled']:
                            rec['cut_ms'] = now_ms() - rec['t0']; state['stalled'] = True; rec['end'] = 'count'
                    continue
                if link is not None:
                    await link.send(writer, data, rec, key)
                    continue
                if bps:
                    step = max(256, int(bps / 8))
                    for i in range(0, len(data), step):
                        writer.write(data[i:i + step])
                        await writer.drain()
                        rec[key] += len(data[i:i + step])
                        await asyncio.sleep(len(data[i:i + step]) / bps)
                    continue
                writer.write(data)
                await writer.drain()
                rec[key] += len(data)
        except (ConnectionError, OSError, asyncio.IncompleteReadError):
            pass
        finally:
            if task is not None: task.cancel()
            # The moment the app closed or reset the connection, unless the lab ended it (killed, died, reset_after):
            # the end of the record itself comes only when both directions are done, up to a trickle step later.
            if client_end and (not rec['end'] or rec.get('cut_ms') is not None) and rec.get('client_end') is None:   # behind a silent cut too: how soon did the app give it up?
                rec['client_end'], rec['client_end_ms'] = client_end, now_ms() - rec['t0']
                state['client_gone'] = True
            state['done'] = True
            if not state['stalled']:
                try:
                    if writer.can_write_eof():
                        writer.write_eof()
                    else:
                        writer.close()
                except Exception:  # noqa: BLE001
                    pass

    async def _socks_connect(self, port, host, dport):
        r, w = await asyncio.open_connection('127.0.0.1', port)
        w.write(b'\x05\x01\x00')
        await w.drain()
        if await r.readexactly(2) != b'\x05\x00':
            raise OSError('socks: no auth method')
        try:
            addr = b'\x01' + socket.inet_aton(host)
        except OSError:
            h = host.encode('idna')
            addr = b'\x03' + bytes([len(h)]) + h
        w.write(b'\x05\x01\x00' + addr + struct.pack('>H', dport))
        await w.drain()
        head = await r.readexactly(4)
        if head[1] != 0:
            raise OSError('socks: reply %d' % head[1])
        atyp = head[3]
        await r.readexactly(4 + 2 if atyp == 1 else 16 + 2 if atyp == 4 else (await r.readexactly(1))[0] + 2)
        return r, w

    # ------------------------------------------------------------ DNS

    class Dns(asyncio.DatagramProtocol):
        def __init__(self, lab):
            self.lab = lab
            self.transport = None

        def connection_made(self, transport):
            self.transport = transport

        def datagram_received(self, data, addr):
            asyncio.ensure_future(self.lab.dns_query(self.transport, data, addr))

    async def dns_query(self, transport, data, addr):
        t0 = now_ms()
        try:
            name, qtype, qend = self._dns_question(data)
        except Exception:  # noqa: BLE001
            return
        rule = next((x for p, x in self.profile.dns if p.fullmatch(name.rstrip('.'))), None)
        action = rule['action'] if rule else 'pass'
        entry = {'t': t0, 'name': name, 'qtype': qtype, 'action': action}
        try:
            if action == 'drop':
                return
            if action == 'delay':
                await asyncio.sleep(float(rule.get('ms', 3000)) / 1000)
                action = 'pass'
            if action == 'nxdomain':
                transport.sendto(self._dns_reply(data, qend, rcode=3), addr)
                return
            if action == 'poison':
                transport.sendto(self._dns_reply(data, qend, a=rule.get('ip', '10.10.34.36') if qtype == 1 else None), addr)
                return
            reply = await self._dns_forward(data)
            if reply:
                transport.sendto(reply, addr)
                entry['rcode'] = reply[3] & 0x0f
            else:
                entry['rcode'] = 'timeout'
        finally:
            entry['ms'] = now_ms() - t0
            self.dns_log.append(entry)
            if len(self.dns_log) > MAX_LOG:
                del self.dns_log[:len(self.dns_log) - MAX_LOG]
            log_line(self.out, 'dns.jsonl', entry)

    @staticmethod
    def _dns_question(data):
        p = 12
        labels = []
        while data[p]:
            n = data[p]
            labels.append(data[p + 1:p + 1 + n].decode('ascii', 'replace'))
            p += 1 + n
        p += 1
        qtype = struct.unpack('>H', data[p:p + 2])[0]
        return '.'.join(labels).lower() + '.', qtype, p + 4

    @staticmethod
    def _dns_reply(query, qend, rcode=0, a=None):
        flags = (0x8180 if query[2] & 0x01 else 0x8080) | rcode     # QR, RD copied, RA, rcode
        a = [a] if isinstance(a, str) else a or []
        an = len(a)
        head = query[:2] + struct.pack('>HHHHH', flags, 1, an, 0, 0)
        out = head + query[12:qend]
        for ip in a:
            out += b'\xc0\x0c' + struct.pack('>HHIH', 1, 1, 60, 4) + socket.inet_aton(ip)
        return out

    async def _dns_forward(self, data):
        loop = asyncio.get_running_loop()
        fut = loop.create_future()

        class P(asyncio.DatagramProtocol):
            def datagram_received(self, d, a):
                if not fut.done():
                    fut.set_result(d)

        transport, _ = await loop.create_datagram_endpoint(P, remote_addr=(self.args.upstream_dns, 53))
        try:
            transport.sendto(data)
            return await asyncio.wait_for(fut, 4)
        except asyncio.TimeoutError:
            return None
        finally:
            transport.close()

    # ------------------------------------------------------------ egress (V2Ray configs through Xray)

    def configure_egress(self, items):
        """items: [{'name', 'link'}]. Each link becomes an Xray outbound (xray-knife's parser, as the config pipeline that
        verified the links uses), with a SOCKS inbound of its own on 127.0.0.1:20001+i."""
        outbounds, inbounds, rules, result = [], [], [], {}
        for i, it in enumerate(items):
            name, port = it['name'], 20001 + i
            entry = {'port': port, 'link': it['link'], 'error': None}
            try:
                u = urllib.parse.urlsplit(it['link'].strip())
                q = dict(urllib.parse.parse_qsl(u.query))
                if u.scheme == 'vless' and q.get('encryption', 'none') != 'none':   # xray-knife does not know VLESS's own encryption
                    ob = {'protocol': 'vless', 'settings': {'vnext': [{'address': u.hostname, 'port': u.port, 'users': [
                        {'id': urllib.parse.unquote(u.username), 'encryption': q['encryption'], 'flow': q.get('flow', '')}]}]},
                        'streamSettings': {'network': q.get('type', 'tcp'), 'security': q.get('security', 'none')}}
                else:
                    p = subprocess.run([self.args.xray_knife, 'parse', '-c', it['link'], '--json'], stdin=subprocess.DEVNULL,
                                       capture_output=True, text=True, timeout=30)
                    j = json.loads(p.stdout[p.stdout.index('{'):])
                    ob = j['outbounds'][0]
                ob['tag'] = 'out-' + name
                # Each exit is checked alone first: Xray refuses a whole config for one outbound it does not accept
                # (run 50785312405: v26.11.9 prohibits VLESS without TLS to a public IP, and every exit was down).
                one = {'log': {'loglevel': 'warning'}, 'outbounds': [ob]}
                one_path = os.path.join(self.out, 'xray-check-%s.json' % name)
                with open(one_path, 'w', encoding='utf-8') as f:
                    json.dump(one, f)
                t1 = subprocess.run([self.args.xray, 'run', '-test', '-c', one_path], capture_output=True, text=True, timeout=60)
                if t1.returncode != 0:
                    raise ValueError('xray refuses it: ' + (t1.stdout + t1.stderr).strip().splitlines()[-1][-200:])
                outbounds.append(ob)
                inbounds.append({'tag': 'in-' + name, 'listen': '127.0.0.1', 'port': port, 'protocol': 'socks',
                                 'settings': {'udp': False}})
                rules.append({'type': 'field', 'inboundTag': ['in-' + name], 'outboundTag': 'out-' + name})
                entry['outbound'] = ob
            except Exception as e:  # noqa: BLE001
                entry['error'] = 'parse: %s: %s' % (type(e).__name__, (str(e) or '')[:160])
            result[name] = entry
        cfg = {'log': {'loglevel': 'warning', 'access': os.path.join(self.out, 'xray-access.log'),
                       'error': os.path.join(self.out, 'xray-error.log')},
               'inbounds': inbounds, 'outbounds': outbounds + [{'tag': 'block', 'protocol': 'blackhole'}],
               'routing': {'rules': rules}}
        path = os.path.join(self.out, 'xray.json')
        with open(path, 'w', encoding='utf-8') as f:
            json.dump(cfg, f, indent=1)
        test = subprocess.run([self.args.xray, 'run', '-test', '-c', path], capture_output=True, text=True, timeout=60)
        if self.xray:
            self.xray.terminate()
            try:
                self.xray.wait(10)
            except subprocess.TimeoutExpired:
                self.xray.kill()
            self.xray = None
        if test.returncode == 0 and inbounds:
            for name in ('xray-access.log', 'xray-error.log'):   # readable by the upload step (Xray makes them 0600)
                path_log = os.path.join(self.out, name)
                open(path_log, 'a').close()
                os.chmod(path_log, 0o644)
            self.xray = subprocess.Popen([self.args.xray, 'run', '-c', path], stdin=subprocess.DEVNULL,
                                         stdout=open(os.path.join(self.out, 'xray-stdout.log'), 'a'),
                                         stderr=subprocess.STDOUT)
            time.sleep(1.5)
        self.egress = result
        return {'test_rc': test.returncode, 'test_out': (test.stdout + test.stderr)[-1500:],
                'egress': {k: {'port': v['port'], 'error': v['error']} for k, v in result.items()}}

    def probe_egress(self, names=None, github_url=None):
        """Through each exit (and the runner's own path, 'direct'): the exit's address and country (Cloudflare's trace,
        over TLS), whether three Telegram datacenters answer an MTProto request, and a GitHub raw download."""
        from concurrent.futures import ThreadPoolExecutor
        targets = [('direct', None)] + [(n, e['port']) for n, e in self.egress.items() if not e.get('error')
                                        and (names is None or n in names)]

        def one(t):
            name, port = t
            r = {'exit': self._probe_http(port, 'www.cloudflare.com', 443, '/cdn-cgi/trace', tls=True)}
            for dc, ip in (('dc2', '149.154.167.51'), ('dc4', '149.154.167.91'), ('dc5', '91.108.56.130')):
                r['tg_' + dc] = self._probe_mtproto(port, ip, 443)
            if github_url:
                u = urllib.parse.urlsplit(github_url)
                r['github'] = self._probe_http(port, u.hostname, 443, u.path, tls=True, keep=200)
            log_line(self.out, 'egress-probe.jsonl', {'t': now_ms(), 'egress': name, 'result': r})
            return name, r

        with ThreadPoolExecutor(max_workers=6) as ex:
            return dict(ex.map(one, targets))

    def _sock(self, port, host, dport, timeout=12):
        if port is None:
            return socket.create_connection((host, dport), timeout=timeout)
        s = socket.create_connection(('127.0.0.1', port), timeout=timeout)
        s.sendall(b'\x05\x01\x00')
        if s.recv(2) != b'\x05\x00':
            raise OSError('socks auth')
        try:
            addr = b'\x01' + socket.inet_aton(host)
        except OSError:
            h = host.encode('idna')
            addr = b'\x03' + bytes([len(h)]) + h
        s.sendall(b'\x05\x01\x00' + addr + struct.pack('>H', dport))
        head = s.recv(4)
        if len(head) < 4 or head[1] != 0:
            raise OSError('socks reply %r' % head)
        s.recv(4 + 2 if head[3] == 1 else 16 + 2 if head[3] == 4 else s.recv(1)[0] + 2)
        return s

    def _probe_http(self, port, host, dport, path, tls, keep=600):
        t0 = time.monotonic()
        try:
            s = self._sock(port, host, dport)
            if tls:
                s = ssl.create_default_context().wrap_socket(s, server_hostname=host)
            s.sendall(('GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: netlab\r\nConnection: close\r\n\r\n' % (path, host)).encode())
            data = b''
            while len(data) < 2_000_000:
                chunk = s.recv(65536)
                if not chunk:
                    break
                data += chunk
            s.close()
            head, _, body = data.partition(b'\r\n\r\n')
            status = head.split(b'\r\n', 1)[0].decode('latin-1', 'replace')
            return {'ok': b' 200 ' in head.split(b'\r\n', 1)[0], 'ms': int((time.monotonic() - t0) * 1000),
                    'status': status, 'bytes': len(body), 'body': body[:keep].decode('utf-8', 'replace')}
        except Exception as e:  # noqa: BLE001
            return {'ok': False, 'ms': int((time.monotonic() - t0) * 1000), 'error': type(e).__name__ + ': ' + str(e)[:120]}

    def _probe_mtproto(self, port, ip, dport):
        """An unencrypted req_pq_multi in the abridged transport; a resPQ back means Telegram answered through this path."""
        t0 = time.monotonic()
        try:
            s = self._sock(port, ip, dport, timeout=10)
            nonce = os.urandom(16)
            body = struct.pack('<I', 0xbe7e8ef1) + nonce
            msg_id = (int(time.time() * 2 ** 32) // 4) * 4
            payload = struct.pack('<qqi', 0, msg_id, len(body)) + body
            s.sendall(b'\xef' + bytes([len(payload) // 4]) + payload)
            s.settimeout(10)
            data = b''
            while len(data) < 41:
                chunk = s.recv(4096)
                if not chunk:
                    break
                data += chunk
            s.close()
            if len(data) >= 41 and data[0] != 0x7f:
                ctor = struct.unpack('<I', data[21:25])[0]
                if ctor == 0x05162463 and data[25:41] == nonce:
                    return {'ok': True, 'ms': int((time.monotonic() - t0) * 1000)}
            return {'ok': False, 'ms': int((time.monotonic() - t0) * 1000), 'error': 'no resPQ (%d bytes)' % len(data)}
        except Exception as e:  # noqa: BLE001
            return {'ok': False, 'ms': int((time.monotonic() - t0) * 1000), 'error': type(e).__name__ + ': ' + str(e)[:120]}

    # ------------------------------------------------------------ control API

    async def control(self, reader, writer):
        try:
            head = await asyncio.wait_for(reader.readuntil(b'\r\n\r\n'), 10)
            line = head.split(b'\r\n', 1)[0].decode()
            method, target = line.split(' ')[:2]
            m = re.search(rb'(?i)content-length:\s*(\d+)', head)
            body = await reader.readexactly(int(m.group(1))) if m else b''
            u = urllib.parse.urlsplit(target)
            q = dict(urllib.parse.parse_qsl(u.query))
            code, obj = 200, None
            if u.path == '/health':
                obj = {'ok': True, 'profile': self.profile.name, 'active': len(self.active), 'conns': self.next_id - 1}
            elif u.path == '/profile' and method == 'GET':
                obj = self.profile.raw
            elif u.path == '/profile' and method == 'POST':
                self.profile = Profile(json.loads(body))
                log_line(self.out, 'profiles.jsonl', {'t': now_ms(), 'profile': self.profile.raw})
                obj = {'ok': True, 'name': self.profile.name}
            elif u.path == '/log':
                since = int(q.get('since', 0))
                obj = {'next': self.next_id, 'conns': [dict(c) for c in self.conns if c['id'] > since]}
            elif u.path == '/dns':
                since = int(q.get('since', 0))
                obj = {'entries': [e for e in self.dns_log if e['t'] >= since]}
            elif u.path == '/kill':
                n = 0
                for rec, ts in list(self.active.values()):
                    rec['end'] = rec['end'] or 'killed'
                    for t in ts:
                        self._reset(t)
                    n += 1
                obj = {'killed': n}
            elif u.path == '/freeze':
                # From now on nothing passes on the open connections (to one host: ?host=), and nothing ends them: the
                # server behind them has vanished, or a middlebox drops the flow without a word.
                n = 0
                for cid, st in list(self.states.items()):
                    rec = self.active[cid][0] if cid in self.active else None
                    if rec is None or st['stalled'] or (q.get('host') and rec['host'] != q['host']):
                        continue
                    st['stalled'] = True
                    rec['end'] = rec['end'] or 'frozen'
                    rec['frozen_ms'] = now_ms() - rec['t0']
                    n += 1
                obj = {'frozen': n}
            elif u.path == '/egress' and method == 'POST':
                obj = await asyncio.get_running_loop().run_in_executor(None, self.configure_egress, json.loads(body))
            elif u.path == '/egress/probe':
                req = json.loads(body) if body else {}
                obj = await asyncio.get_running_loop().run_in_executor(
                    None, self.probe_egress, req.get('names'), req.get('github_url'))
            else:
                code, obj = 404, {'error': 'no such path'}
        except Exception as e:  # noqa: BLE001
            code, obj = 500, {'error': type(e).__name__ + ': ' + str(e), 'trace': traceback.format_exc()[-800:]}
        data = json.dumps(obj, ensure_ascii=False).encode()
        writer.write(b'HTTP/1.1 %d X\r\nContent-Type: application/json\r\nContent-Length: %d\r\nConnection: close\r\n\r\n'
                     % (code, len(data)) + data)
        try:
            await writer.drain()
        finally:
            writer.close()

    async def flap_watch(self):
        """At the start of each down window of a flapping profile, every open connection is reset (the network went)."""
        was_down = False
        while True:
            await asyncio.sleep(0.25)
            down = self.profile.flap_down()
            if down and not was_down:
                for rec, ts in list(self.active.values()):
                    rec['end'] = rec['end'] or 'flap_reset'
                    for t in ts:
                        self._reset(t)
            was_down = down

    async def main(self):
        asyncio.ensure_future(self.flap_watch())
        h, p = self.args.listen.rsplit(':', 1)
        await asyncio.start_server(self.handle, h, int(p), limit=1 << 20, backlog=512)
        h, p = self.args.control.rsplit(':', 1)
        await asyncio.start_server(self.control, h, int(p))
        if self.args.dns:
            h, p = self.args.dns.rsplit(':', 1)
            await asyncio.get_running_loop().create_datagram_endpoint(lambda: Lab.Dns(self), local_addr=(h, int(p)))
        print('netlab: proxy %s, control %s, dns %s' % (self.args.listen, self.args.control, self.args.dns), flush=True)
        await asyncio.Event().wait()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--listen', default='127.0.0.1:18118')
    ap.add_argument('--control', default='127.0.0.1:18119')
    ap.add_argument('--dns', default='127.0.0.2:53', help='empty: no DNS server')
    ap.add_argument('--upstream-dns', default='127.0.0.53')
    ap.add_argument('--out', default='out/netlab')
    ap.add_argument('--xray', default='xray')
    ap.add_argument('--xray-knife', default='xray-knife')
    args = ap.parse_args()
    lab = Lab(args)
    try:
        asyncio.run(lab.main())
    finally:
        if lab.xray:
            lab.xray.terminate()


if __name__ == '__main__':
    main()
