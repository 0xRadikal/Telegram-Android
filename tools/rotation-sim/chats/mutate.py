"""Deliberate bugs in ChatPages and PageSize: chats.sh has to notice each. Usage: python3 -I tools/rotation-sim/chats/mutate.py [<parts of names>]"""
import os, shutil, subprocess, sys, tempfile
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
A = 'android/TMessagesProj/src/main/java/org/telegram/utils/network/ChatPages.java'
P = 'core/src/main/java/org/telegram/utils/network/PageSize.java'
M = [
 ('baseline (no change)', A, '', ''),
 ('a page counts for the connection before', A, "                        look(); // first: it may have come over a new connection\n", ""),
 ('a loss is never noticed', A, "            size.lost(); // what comes next comes over another connection\n", ""),
 ('a loss is noticed twice a second at most', A, "            NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.didUpdateConnectionState);\n", ""),
 ('a blip is a loss', A, "BLIP_MS = 100;", "BLIP_MS = 0;"),
 ('what comes is not counted', A, "                        size.arrived(rows, path);\n", ""),
 ('nobody waits for a late page', A, "                    ConnectionsManager.getInstance(account).cancelRequest(token, true);\n", ""),
 ('a late page is asked for again as it was', A, "                    size.late(limit, path);\n", ""),
 ('late is late, whatever came', P, "waitedMs >= PATIENCE_MS && lost > 0 && received >= SOME_BYTES;", "waitedMs >= PATIENCE_MS;"),
 ('no patience', P, "PATIENCE_MS = 30_000;", "PATIENCE_MS = 12_000;"),
 ('a hundred at once, as Telegram asks', P, "Math.max(start, proven)", "max"),
 ('twice as many as have come', P, "carried += rows;", "carried += 2 * rows;"),
]
only = sys.argv[1:]
killed = tried = 0
for i, (name, rel, old, new) in enumerate(M):
    if i and only and not any(o in name for o in only):
        continue
    w = tempfile.mkdtemp(prefix='proxylists-chatmut-')
    for d in ('core/src/main', 'android/TMessagesProj/src/main', 'tools/rotation-sim'):
        shutil.copytree(os.path.join(ROOT, d), os.path.join(w, d))
    if old:
        s = open(os.path.join(w, rel), encoding='utf-8').read()
        if s.count(old) != 1:
            sys.exit('PATTERN NOT FOUND (once): ' + name)
        open(os.path.join(w, rel), 'w', encoding='utf-8').write(s.replace(old, new))
    ok = all(subprocess.run(['bash', os.path.join(w, 'tools/rotation-sim/chats.sh'), '8', row], capture_output=True).returncode == 0 for row in ('480', '960'))
    shutil.rmtree(w)
    if i == 0:
        print('BASELINE:', 'PASS' if ok else 'FAIL', flush=True)
        if not ok:
            sys.exit(1)
        continue
    tried += 1
    killed += not ok
    print(name + ':', 'SURVIVED' if ok else 'KILLED', flush=True)
print('%d/%d killed' % (killed, tried))
