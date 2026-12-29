"""A model of the app's proxy checks on one link that they share (REVIEW R189): how many checks at once give right verdicts,
and how long a list takes. It exists to choose the rule of core CheckPace before it is written in Java, and to show what the
rule costs on lists full of blocked proxies.

The link: one queue up and one down, bytes leave in 512-byte pieces at the link's rate (as netlab.py's SharedLink), plus a
one-way delay with jitter, plus Telegram's own traffic. A check costs what run 50920962642 measured: a plain proxy about
0.9 KB up and 0.75 KB down, a fake-TLS one 2.4 KB up and 2 to 8 KB down (its server's certificates) in two exchanges. Since REVIEW R250 a check
goes on after its first answer: five questions, or three where that one took over a second, each 280 bytes up and 150 down
(run 52385661764); the pace gets the time of the first answer. The engine gives a check 10 s, and
when its request has no answer after 5 s it opens a second connection and starts again: no check of that run that did so
was answered in time. The bytes of a check that ran out of time still leave through the link. A failed first try gets one more
try at least 5 s later, after the queue's first tries; two failures make a proxy Unavailable (ProxyCheckScheduler).

Usage: python3 -I model.py            the table for the present rule (8 at once) and for the new one
"""
import heapq
import random
import sys

TIMEOUT = 10.0
RESTART = 5.0             # the engine's request_timeout
BACKGROUND = (150, 700)   # Telegram's own bytes a second, up and down, on the slow links of that run


class Sim:
    def __init__(self, seed):
        self.t, self.q, self.n, self.rnd = 0.0, [], 0, random.Random(seed)

    def at(self, dt, fn, *a):
        self.n += 1
        heapq.heappush(self.q, (self.t + dt, self.n, fn, a))

    def run(self, until):
        while self.q and self.q[0][0] <= until:
            self.t, _, fn, a = heapq.heappop(self.q)
            fn(*a)


class Link:
    def __init__(self, sim, up, down, delay, jitter):
        self.sim, self.rate, self.free, self.delay, self.jitter = sim, {'up': up, 'down': down}, {'up': 0.0, 'down': 0.0}, delay, jitter

    def send(self, way, size, then, alive=lambda: True):
        """size bytes in pieces, taking turns with everyone else's; then() when the last piece has arrived."""
        def piece(left):
            if left <= 0:
                self.sim.at(max(0.0, self.delay + self.sim.rnd.uniform(-self.jitter, self.jitter)), then)
                return
            n = min(512, left)
            self.free[way] = max(self.sim.t, self.free[way]) + n / self.rate[way]
            self.sim.at(self.free[way] - self.sim.t, piece, left - n)
        piece(size)


class Fixed:
    """The app before R189: always 8, and nobody goes last."""
    DEAD_LAST = False
    MAX = 8

    def __init__(self, n=8):
        self.n = n

    def room(self, running, heavy, now):
        return len(running) < self.n

    def finished(self, started, now, ok, heavy, worked=False):
        pass


class Pace:
    """The rule of core CheckPace and CheckQueue (keep them alike: alike.py replays the same checks through both).

    Full speed, eight checks, unless the link shows that it cannot carry them:
    1. An answer near the engine's limit (SLOW, for a fake-TLS proxy SLOW_HEAVY) halves the pace, never under MIN; every
       second answer with room to spare (FAST, FAST_HEAVY) adds one, if the pace was used: checks that answered in the
       same time must have filled it but for one place. An answer beside dead proxies had the link to itself.
    2. While nothing answers, each check that ends in silence gives its place back, down to MIN. If MIN at once get no
       answer for TRIAL either, it is not our load: back to full speed until something answers. A link that has answered,
       but slowly, gets twice as long: at eight at once such a link would answer nothing again.
    3. A QUICK answer proves the link for TRUST (eight checks of its size still fit into the engine's 10 s), and so does
       a list that came quickly: back to full speed, slow answers and silence are then the proxies' own. But a phone may
       fall back to GPRS a moment later: DISPROOF signs of that since the last quick answer put it in doubt (R210), an
       answer near the limit, or silence of a proxy that had answered the last time. Then the app asks the proxy that gave
       the proof once more: if it answers as quickly, the others have been blocked, and all goes on; if not, the proof is
       over. The trial that follows is short, TRIAL_AFTER. Where a slow answer has lowered the pace in the last TRUST, half of the
       last eight answers have to be quick: one may be luck (R250).
    4. At a reduced pace a fake-TLS check counts as two, because it moves three times the bytes of a plain one; and a plain
       check silent for half as long again as plain answers take is not counted: it is dead.
    """
    DEAD_LAST = True          # CheckQueue: proxies known to be dead go after all others, also after their second tries (R210)
    MAX, MIN, HEAVY = 8, 2, 2
    SLOW, FAST, QUICK, SILENT = 6.0, 3.0, 1.2, 9.0
    SLOW_HEAVY, FAST_HEAVY = 8.0, 5.0
    RATHER_QUICK, ONE_IS_ENOUGH = 1.5, False
    TRIAL, TRUST = 40.0, 180.0
    DISPROOF, TRIAL_AFTER = 4, 20.0

    def __init__(self, quick_at=None):
        self.halves = 2 * self.MAX  # the pace, in half checks
        self.silent = 0             # checks that ended in silence since the last answer
        self.cut_at = -1e9          # when the pace last went down: checks started before it ran at the old one
        self.last_answer = -1e9
        self.quick_at = -1e9 if quick_at is None else quick_at
        self.trial_since = None     # since when MIN at once have been getting no answer
        self.not_our_load = False
        self.plain_takes = 0.0      # plain answers at the reduced pace, the slowest lately; 0: none yet
        self.slowly = False         # the last answer was not a quick one
        self.last = []              # of the last eight answers: were they rather quick ones
        self.answers = []           # (when, weight) of the latest answers, as far back as a fast check may have started
        self.signs = 0              # against the proof, since the last quick answer
        self.in_doubt = False       # there were DISPROOF of these: the one that gave the proof is asked again
        self.disproved = False      # it did not answer quickly, and nothing has answered since

    def limit(self):
        return max(self.MIN, self.halves // 2 - self.silent)

    def patience(self):
        if self.limit() >= self.MAX or self.plain_takes == 0.0:
            return 1e9
        return max(self.SLOW, 1.5 * self.plain_takes)

    def room(self, running, heavy, now):
        """running: (started, heavy) of every running check."""
        limit = self.limit()
        if len(running) >= self.MAX:
            return False
        if limit >= self.MAX:
            return True
        patience = self.patience()
        n = sum(self.HEAVY if h else 1 for t, h in running if h or now - t < patience)
        return n + (self.HEAVY if heavy else 1) <= limit

    def _slower(self, now, to):
        self.halves, self.cut_at, self.plain_takes = 2 * to, now, 0.0

    def quick(self, now):
        """The link is proven quick: by a quick answer, or by a list that came quickly."""
        self.quick_at, self.halves, self.silent, self.trial_since, self.slowly = now, 2 * self.MAX, 0, None, False
        self.signs, self.in_doubt, self.disproved = 0, False, False

    def disprove(self):
        """The proxy that gave the proof did not answer quickly either, or there is none."""
        if self.in_doubt:
            self.in_doubt, self.quick_at, self.disproved = False, -1e9, True

    def finished(self, started, now, ok, heavy, worked=False):
        """worked: the proxy had answered the last time, so its silence is news."""
        took = now - started
        if now - self.quick_at < self.TRUST and self.quick_at < started:
            if (took >= (self.SLOW_HEAVY if heavy else self.SLOW)) if ok else (worked and took >= self.SILENT):
                self.signs += 1
                self.in_doubt = self.in_doubt or self.signs >= self.DISPROOF
        if ok:
            self.last_answer = now
            self.trial_since, self.not_our_load, self.disproved = None, False, False
            self.slowly = took > self.QUICK
            self.last = (self.last + [took <= self.RATHER_QUICK])[-8:]
            if not self.slowly and (self.ONE_IS_ENOUGH or now - self.cut_at >= self.TRUST or 2 * sum(self.last) >= len(self.last)):
                self.quick(now)
                return
            self.answers = [a for a in self.answers if now - a[0] < self.FAST_HEAVY] + [(now, self.HEAVY if heavy else 1)]
            if self.silent:
                self._slower(now, self.limit())      # it answered at the pace that silence had left
                self.silent = 0
            if started < self.cut_at:
                return                               # at the old pace: it says nothing about this one
            if not heavy:
                self.plain_takes = max(took, 0.8 * self.plain_takes)
            if took >= (self.SLOW_HEAVY if heavy else self.SLOW):
                if self.halves // 2 > self.MIN and now - self.quick_at >= self.TRUST:
                    self._slower(now, max(self.MIN, self.halves // 4))
            elif took <= (self.FAST_HEAVY if heavy else self.FAST) and self.halves < 2 * self.MAX:
                if sum(w for t, w in self.answers if t > started) >= self.halves // 2 - 1:
                    self.halves += 1
            return
        if took < self.SILENT or self.last_answer >= started or now - self.quick_at < self.TRUST or self.not_our_load:
            return                                   # refused, or others answered meanwhile, or the link is proven: it is dead
        trial = self.TRIAL_AFTER if self.disproved else (2 if self.slowly else 1) * self.TRIAL
        if self.trial_since is not None and now - self.trial_since >= trial:
            self.halves, self.silent, self.trial_since, self.not_our_load = 2 * self.MAX, 0, None, True
            return
        self.silent = min(self.MAX, self.silent + 1)
        if self.limit() == self.MIN and self.trial_since is None:
            self.trial_since = now


class UntilR210(Pace):
    """The rule before REVIEW R210: nothing but time ends a proof, and second tries go behind the dead ones."""
    DEAD_LAST, DISPROOF = False, 10 ** 9


class UntilR250(Pace):
    """With the limit for a quick answer that was right while a check was one question. And one such answer was proof enough."""
    QUICK, ONE_IS_ENOUGH = 1.5, True


class App:
    QUESTIONS, SLOW_ANSWER, QUESTIONS_SLOW = 5, 1.0, 3      # of a check, and of one whose first answer took longer than that
    QUESTION, QUESTION_GAP = (280, 150), 0.03               # bytes up and down of each further one

    def __init__(self, sim, link, proxies, pace, connected=True, prover=True):
        self.prover, self.asked = prover, False      # does the proxy that gave the proof still work?
        self.sim, self.link, self.pace, self.connected = sim, link, pace, connected
        self.queue = sorted(((p, 1) for p in proxies), key=lambda q: q[0]['known'] == 'dead')  # last of all (R205)
        self.tried = set()
        self.running, self.verdict, self.times, self.last_answer = {}, {}, [], -1e9
        self.waiting = []
        self.answered_at = {}
        self.end = None
        self.total = len(proxies)

    def pump(self):
        if self.pace.DEAD_LAST:
            self.queue.sort(key=lambda q: q[0]['known'] == 'dead')
        while self.queue and self.pace.room(self.running.values(), self.queue[0][0]['heavy'], self.sim.t):
            p, attempt = self.queue.pop(0)
            self.start(p, attempt)

    def start(self, p, attempt):
        state = {'done': False, 'connection': 0}
        t0 = self.sim.t
        self.running[p['id']] = (t0, p['heavy'])
        for dt in (6.01, 7.5, 9.0):              # the app looks again when a running check may no longer count
            self.sim.at(dt, self.pump)

        def finish(ok):
            if state['done']:
                return
            state['done'] = True
            took = self.sim.t - t0
            further = (self.QUESTIONS if took <= self.SLOW_ANSWER else self.QUESTIONS_SLOW) - 1 if ok else 0
            if further <= 0:
                end(ok, took)
                return
            left = [further]

            def answered():
                left[0] -= 1
                if left[0] == 0:
                    end(True, took)
            for i in range(further):
                self.sim.at(i * self.QUESTION_GAP, self.link.send, 'up', self.QUESTION[0], lambda: self.link.send('down', self.QUESTION[1], answered))

        def end(ok, took):
            del self.running[p['id']]
            now = self.sim.t
            self.pace.finished(now - took, now, ok, p['heavy'], p['known'] == 'worked' and p['id'] not in self.tried)
            self.tried.add(p['id'])
            if getattr(self.pace, 'in_doubt', False) and not self.asked:
                self.ask_for_proof()
            if ok:
                self.times.append(took)
                self.last_answer = now
                self.verdict[p['id']] = True
                self.answered_at[p['id']] = now
                self.retries()
            elif attempt == 1 and p['known'] != 'dead':  # one known to be dead gets no second try
                self.waiting.append((now, p))
                self.sim.at(5.0, self.retries)
            else:
                self.verdict[p['id']] = False
            if len(self.verdict) == self.total and self.end is None:
                self.end = now
            self.pump()

        alive = lambda: not state['done']  # noqa: E731
        self.sim.at(TIMEOUT, finish, False)
        rtt = 2 * self.link.delay + 0.1
        if p['kind'] in ('dead', 'refused'):     # the engine tries a proxy that refuses until its 10 s are over (459 of 459)
            return
        L = self.link
        if p['kind'] == 'throttled':     # the proxy's own slowness: 2 to 9 s that the link does not feel
            self.sim.at(self.sim.rnd.uniform(2, 9), finish, True)
            return
        chain = [('up', 1750), ('down', p['hello']), ('up', 650), ('down', 700)] if p['heavy'] else [('up', 900), ('down', 750)]
        request = len(chain) - 2                 # the exchange that carries the request

        def step(i, connection):
            if state['done'] or connection != state['connection']:
                return
            if i == len(chain):
                finish(True)
                return
            if i == request:
                self.sim.at(RESTART, again, connection)
            L.send(chain[i][0], chain[i][1], lambda: step(i + 1, connection), alive if i else (lambda: True))

        def again(connection):                   # no answer 5 s after the request: a new connection, from the start
            if not state['done'] and connection == state['connection']:
                state['connection'] += 1
                self.sim.at(rtt, step, 0, state['connection'])
        self.sim.at(rtt, step, 0, 0)

    def ask_for_proof(self):
        """The one that gave the proof is checked by itself; a proof is an answer within QUICK."""
        self.asked, state, L = True, {'over': False}, self.link

        def over(ok):
            if state['over']:
                return
            state['over'], self.asked = True, False
            if ok:
                self.pace.quick(self.sim.t)
            else:
                self.pace.disprove()
            self.pump()
        self.sim.at(self.pace.QUICK, over, False)
        if self.prover:
            self.sim.at(2 * L.delay + 0.1, L.send, 'up', 900, lambda: L.send('down', 750, lambda: over(True)))

    def retries(self):
        now, left = self.sim.t, []
        for failed, p in self.waiting:
            if now >= failed + 5.0 and (self.connected or self.last_answer > failed):
                self.queue.append((p, 2))
            else:
                left.append((failed, p))
        self.waiting = left
        self.pump()


NETS = {   # up B/s, down B/s, one-way delay s, jitter s
    'broadband': (1e6, 4e6, 0.05, 0.02), 'slow DSL 128k': (8e3, 16e3, 0.08, 0.03), 'satellite': (6e4, 2.5e5, 0.7, 0.3),
    'EDGE': (3000, 6000, 0.15, 0.05), 'GPRS': (1500, 3500, 0.4, 0.2), 'poor 2G': (800, 1500, 0.6, 0.3)}


FAKE_TLS = 0.34   # 32 to 36 of the 100 proxies in the lists of runs 50843164384 to 50936869400 (ProxyLink.isFakeTls)


def proxies(n, dead, refused, rnd, throttled=0.0, known='new'):
    """The proxies of a list: so many dead, so many refused, and FAKE_TLS of them with a fake-TLS secret. known: 'new' (never
    checked), 'known' (each one's last check told what it still is), 'blocked' (all of them had answered)."""
    out = []
    for i in range(n):
        x = rnd.random()
        kind = 'dead' if x < dead else 'refused' if x < dead + refused else 'throttled' if x < dead + refused + throttled \
            else ('tls' if rnd.random() < FAKE_TLS else 'plain')
        x = rnd.random()             # the server's part of a fake-TLS hello: median 2.1 KB, a tenth over 7 KB (run 50910221353)
        hello = int(rnd.uniform(1500, 2400) if x < .55 else rnd.uniform(2400, 5000) if x < .85 else rnd.uniform(5000, 7500))
        out.append({'id': i, 'kind': kind, 'hello': hello, 'heavy': kind == 'tls' or (kind in ('dead', 'refused') and rnd.random() < FAKE_TLS),
                    'known': None if known == 'new' else 'dead' if known == 'known' and kind in ('dead', 'refused') else 'worked'})
    return out


def one(net, dead, refused, pace, seed, n=100, connected=True, throttled=0.0, known='new', prover=True, app=App, others=BACKGROUND):
    sim = Sim(seed)
    link = Link(sim, *NETS[net])
    px = proxies(n, dead, refused, sim.rnd, throttled, known)
    app = app(sim, link, px, pace, connected, prover)

    def chatter():
        if app.end is None:
            link.send('up', others[0], lambda: None)
            link.send('down', others[1], lambda: None)
            sim.at(1.0, chatter)
    chatter()
    app.pump()
    sim.run(6000)
    good = [p for p in px if p['kind'] in ('tls', 'plain', 'throttled')]
    wrong = sum(1 for p in good if app.verdict.get(p['id']) is False)
    first = min((t for p, t in app.answered_at.items()), default=None)
    return app.end if app.end is not None else float('inf'), wrong, len(good), first, app.times


def row(net, dead, refused, make, seeds=12, **kw):
    r = [one(net, dead, refused, make(), s, **kw) for s in range(seeds)]
    ends = sorted(x[0] for x in r)
    good = sum(x[2] for x in r)
    ts = sorted(t for x in r for t in x[4])
    firsts = sorted(x[3] for x in r if x[3] is not None)
    return (ends[len(ends) // 2], 100.0 * sum(x[1] for x in r) / max(1, good), ts[len(ts) // 2] if ts else None,
            sum(firsts) / len(firsts) if firsts else None)


if __name__ == '__main__':
    cases = [('broadband', .45, .10, .15), ('broadband', 0, 0), ('broadband', .3, .1), ('broadband', .6, .1), ('broadband', .9, .05), ('broadband', 1, 0),
             ('slow DSL 128k', 0, 0), ('slow DSL 128k', .6, .1), ('satellite', 0, 0), ('satellite', .6, .1),
             ('EDGE', 0, 0), ('EDGE', .6, .1), ('GPRS', 0, 0), ('GPRS', .3, .1), ('GPRS', .6, .1), ('GPRS', .9, .05),
             ('poor 2G', 0, 0), ('poor 2G', .6, .1)]
    print('Per case: seconds until every proxy has its verdict; working proxies called Unavailable; median answer;')
    print('mean seconds until the first working proxy is found. "list": the list had just been downloaded quickly.')
    print('%-14s %-13s | %-32s | %-32s | %s' % ('network', 'dead/refused', '8 at once (before R189)', 'CheckPace', 'CheckPace, list'))
    f = lambda x: '%4.0f s %5.1f%% %6s %6s' % (x[0], x[1], '%.1f s' % x[2] if x[2] else '-', '%.1f s' % x[3] if x[3] else '-')  # noqa: E731
    for net, d, rf, *more in cases:
        fast_list, kw = NETS[net][1] >= 8000, {'throttled': more[0]} if more else {}
        print('%-14s %3d%% / %2d%%    | %-32s | %-32s | %s' % ('Iran, OONI mix' if more else net, d * 100, rf * 100,
              f(row(net, d, rf, Fixed, **kw)), f(row(net, d, rf, Pace, **kw)),
              f(row(net, d, rf, lambda: Pace(0.0), **kw)) if fast_list else 'the list came slowly: the same'))
        sys.stdout.flush()
    print()
    print('A list that had been checked before (R210): "known", the dead ones were dead then, too; "blocked", all had worked.')
    print('%-14s %-13s %-8s %-28s | %-32s | %s' % ('network', 'dead/refused', 'list', 'the link', 'until R210', 'CheckPace'))
    for net, d, rf, known in [('broadband', .6, .1, 'known'), ('broadband', .85, .1, 'blocked'), ('EDGE', .6, .1, 'known'), ('GPRS', 0, 0, 'known'),
                              ('GPRS', .3, .1, 'known'), ('GPRS', .6, .1, 'known'), ('poor 2G', .3, .1, 'known')]:
        for text, quick, prover in (('quick a moment ago', 0.0, True), ('the same, its proof blocked', 0.0, False), ('nothing known', None, False)):
            if not prover and quick is not None and known != 'blocked':
                continue
            print('%-14s %3d%% / %2d%%    %-8s %-28s | %-32s | %s' % (net, d * 100, rf * 100, known, text,
                  f(row(net, d, rf, lambda q=quick: UntilR210(q), known=known)), f(row(net, d, rf, lambda q=quick: Pace(q), known=known, prover=prover))))
            sys.stdout.flush()
    print()
    print('More than one question a check (R250). "others": what other apps and Telegram itself take of the link, bytes a second up and down.')

    class OneQuestion(App):
        QUESTIONS = QUESTIONS_SLOW = 1

    class AlwaysFive(App):
        QUESTIONS_SLOW = 5
    print('%-14s %-13s %-12s | %-32s | %-32s | %s' % ('network', 'dead/refused', 'others', 'one question, quick is 1.5 s', 'always five, quick is 1.5 s', 'as it is'))
    for net, d, rf in [('broadband', 0, 0), ('slow DSL 128k', 0, 0), ('satellite', 0, 0), ('EDGE', 0, 0), ('EDGE', .3, .1), ('EDGE', .6, .1), ('GPRS', 0, 0), ('GPRS', .6, .1)]:
        for others in (BACKGROUND, (300, 2200)):
            print('%-14s %3d%% / %2d%%    %4d / %4d  | %-32s | %-32s | %s' % (net, d * 100, rf * 100, others[0], others[1],
                  f(row(net, d, rf, UntilR250, app=OneQuestion, others=others)), f(row(net, d, rf, UntilR250, app=AlwaysFive, others=others)), f(row(net, d, rf, Pace, others=others))))
            sys.stdout.flush()
