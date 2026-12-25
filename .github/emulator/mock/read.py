#!/usr/bin/env python3
"""What a lab run of account.py found. Usage: read.py <unpacked results> [<those of another build>...]
The chats side by side: s to the first chats / 100 / 400, for every repeat, from the app's own log (each case is a process of its own).
They count from the moment the app asks for the list: how long it takes to get there is the machine's matter (5.5 or 10 s, runs 51713830330
and 51750543222, and two builds seemed to differ by that). Everything else one line per step. Standard library only."""
import collections
import json
import os
import re
import sys


def results(d):
    return json.load(open(os.path.join(d, 'results.json'), encoding='utf-8'))


def chats(d):
    steps = [s for s in results(d)['steps'] if s['step'] == 'chats']
    apps = collections.OrderedDict()
    for line in open(os.path.join(d, 'logcat-app.txt'), encoding='utf-8', errors='replace'):
        m = re.match(r'\s*(\d{10}\.\d{3})\s+(\d+)\s', line)
        if not m or m.group(2) not in apps and 'tgnet' not in line and 'tmessages' not in line:
            continue
        t, app = float(m.group(1)), apps.setdefault(m.group(2), {'t': None, 'pages': []})
        if app['t'] is None and re.search(r'folderId = 0 load cacheOffset = \d+ count = \d+ cache = false', line):
            app['t'] = t
        page = re.search(r'loaded folderId 0 loadType 0 count (\d+)', line)
        if page and app['t'] is not None:
            app['pages'].append((t - app['t'], int(page.group(1))))
    out = collections.OrderedDict()
    for step, app in zip(steps, list(apps.values())[len(apps) - len(steps):]):     # the first process may be the installation's
        got, at = 0, {}
        for t, n in app['pages']:
            got += n
            for want in (1, 100, 400):
                if got >= want:
                    at.setdefault(want, t)
        out.setdefault((step['net'], step['engine']), []).append([at.get(want) for want in (1, 100, 400)])
    return out


def main():
    runs = [chats(d) for d in sys.argv[1:]]
    number = lambda x: '  -- ' if x is None else '%5.1f' % x
    for case in runs[0]:
        print(case[0].ljust(9), case[1].ljust(8), ' || '.join(' ; '.join('/'.join(map(number, r)) for r in run.get(case, [])) for run in runs))
    for d in sys.argv[1:]:
        r = results(d)
        for s in r['steps']:
            if s['step'] not in ('chats', 'install'):
                print(os.path.basename(d.rstrip('/')), s['step'], 'ok' if s.get('ok') else 'NOT OK',
                      {k: v for k, v in s.items() if k not in ('step', 'ok', 'log', 'engine_log', 'head', 'rows', 'tried')})
        if r.get('error'):
            print(d, 'ERROR', r['error'])


if __name__ == '__main__':
    main()
