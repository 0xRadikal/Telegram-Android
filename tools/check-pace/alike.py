"""Is the rule of model.py the rule of core CheckPace.java? Random runs of checks go through both; the pace and the
patience must be equal after every step. Usage: python3 alike.py [core directory] [runs]"""
import importlib.util
import os
import random
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
CORE = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, '..', '..', 'core')
RUNS = int(sys.argv[2]) if len(sys.argv) > 2 else 400
spec = importlib.util.spec_from_file_location('model', os.path.join(HERE, 'model.py'))
model = importlib.util.module_from_spec(spec)
spec.loader.exec_module(model)


def steps(rnd):
    """One run: times in ms on the thresholds' own grid, so that every boundary is hit often."""
    t, out, proof = 0, [('new',)], None
    mood = rnd.choice(['quick', 'slow', 'silent', 'mixed'])
    worked = rnd.choice([0, .5, 1])                          # how many of the proxies had answered the last time
    for _ in range(rnd.randrange(5, 120)):
        t += rnd.choice([0, 0, 1, 250, 1000, 5000, 10000, 19999, 20000, 30000, 39999, 40000, 79999, 80000])
        if proof is not None and rnd.random() < 0.1:         # to the very end of the proof
            t = max(t, proof + int(model.Pace.TRUST * 1000) + rnd.choice([-1, 0, 1]))
        if rnd.random() < 0.03:
            out.append(('quick', t))
            proof = t
            continue
        if rnd.random() < 0.05:                               # the one that gave the proof was silent (or there is no doubt)
            out.append(('disprove',))
        if rnd.random() < 0.05:
            mood = rnd.choice(['quick', 'slow', 'silent', 'mixed'])
        ok = rnd.random() < {'quick': .8, 'slow': .6, 'silent': .05, 'mixed': .5}[mood]
        took = rnd.choice({'quick': [300, 1199, 1200, 1201, 2500],
                           'slow': [2999, 3000, 3001, 4500, 4999, 5000, 5001, 5999, 6000, 6001, 7999, 8000, 8001, 9900],
                           'silent': [9000, 10000],
                           'mixed': [300, 1200, 1201, 3000, 3001, 5000, 5001, 5999, 6000, 7999, 8000, 9999]}[mood]) if ok \
            else rnd.choice([20, 400, 8999, 9000, 10000, 10000, 10000, 10000])
        t = max(t, took)
        if ok and took <= int(model.Pace.QUICK * 1000):
            proof = t
        out.append((t - took, t, ok, rnd.random() < model.FAKE_TLS, rnd.random() < worked))
    return out


class Ms(model.Pace):
    """The model's rule in whole ms, as Java computes it."""
    SLOW, FAST, QUICK, RATHER_QUICK, SILENT, SLOW_HEAVY, FAST_HEAVY, TRIAL, TRUST, TRIAL_AFTER = (int(x * 1000) for x in (
        model.Pace.SLOW, model.Pace.FAST, model.Pace.QUICK, model.Pace.RATHER_QUICK, model.Pace.SILENT, model.Pace.SLOW_HEAVY, model.Pace.FAST_HEAVY,
        model.Pace.TRIAL, model.Pace.TRUST, model.Pace.TRIAL_AFTER))


def main():
    rnd = random.Random(20261222)
    seq = [s for _ in range(RUNS) for s in steps(rnd)]
    text = ''.join(s[0] + '\n' if s[0] in ('new', 'disprove') else 'quick %d\n' % s[1] if s[0] == 'quick' else '%d %d %d %d %d\n' % s for s in seq)
    with tempfile.TemporaryDirectory() as out:
        src = os.path.join(CORE, 'src/main/java/org/telegram/utils/proxy/lists/CheckPace.java')
        subprocess.run(['javac', '-d', out, src, os.path.join(HERE, 'Replay.java')], check=True)
        java = subprocess.run(['java', '-cp', out, 'Replay'], input=text, capture_output=True, text=True, check=True).stdout.split('\n')
    p, seen, reduced, disproved = None, set(), 0, 0
    for i, s in enumerate(seq):
        if s[0] == 'new':
            p = Ms()
        elif s[0] == 'quick':
            p.quick(s[1])
        elif s[0] == 'disprove':
            disproved += p.in_doubt
            p.disprove()
        else:
            p.finished(*s)
        patience = p.patience()
        want = '%d %d %d' % (p.limit(), 2 ** 63 - 1 if patience >= 1e9 else int(patience), p.in_doubt)
        # the model keeps 0.8 of the slowest answer as a float, Java in whole ms: up to 3 ms apart after many steps
        a, b = want.split(), java[i].split()
        if a[0] != b[0] or a[2] != b[2] or abs(int(a[1]) - int(b[1])) > 8:
            print('DIFFERENT at step %d (%s): model %s, Java %s' % (i, s, want, java[i]))
            return 1
        seen.add(p.limit())
        reduced += p.limit() < 8
    print('alike: %d runs, %d steps; every pace seen: %s; %d steps at a reduced one; %d proofs ended' % (RUNS, len(seq), sorted(seen), reduced, disproved))
    return 0


if __name__ == '__main__':
    sys.exit(main())
