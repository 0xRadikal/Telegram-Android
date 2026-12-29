"""Deliberate bugs in ChatPages and PageSize, and in the model's idea of the native code: chats.sh has to notice each. Usage: python3 -I tools/rotation-sim/chats/mutate.py [<parts of names>]"""
import os, shutil, subprocess, sys, tempfile
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
A = 'android/TMessagesProj/src/main/java/org/telegram/utils/network/ChatPages.java'
P = 'core/src/main/java/org/telegram/utils/network/PageSize.java'
N = 'tools/rotation-sim/chats/SimChats.java'
M = [
 ('baseline (no change)', A, '', ''),
 ('a loss is never noticed', A, "        if (told > 0 && !waited.isEmpty()) {", "        if (false) {"),
 ('nobody looks again', A, "        if (!waited.isEmpty()) {\n            AndroidUtilities.runOnUIThread(look, LOOK_MS);\n        }\n    }", "    }"),
 ('what is not wanted is asked for all the same', A, "                ConnectionsManager.getInstance(account).cancelRequest(token, true);\n", ""),
 ('a page of the old list is heard (R247)', A, "over.compareAndSet(false, true) && asked == session;", "over.compareAndSet(false, true);"),
 ('a page of the old list stands in the way for ever (R253)', A, "                    w.drop();\n                } else if", "                } else if"),
 ('a large page first (R253)', A, "new PageSize(100, 10)", "new PageSize(100, 100)"),
 ('three at a time (R253)', A, "new PageSize(100, 10)", "new PageSize(3, 3)"),
 ('a hundred, whatever becomes of them', P, "        return limited ? ", "        return false ? "),
 ('nothing is told, all is guessed (R253)', P, "        if (cut > 0) {", "        if (false) {"),
 ('nothing is guessed (R253)', P, "        if (bytes >= TOLD_FROM) {", "        if (true) {"),
 ('the weight is not learned (R253)', P, "            weight = (int) Math.max(LIGHT, Math.min(HEAVIEST, cut / page.rows));\n", ""),
 ('beside others it waits for ever (R253)', P, "++page.cut < (bytes >= ROOM_FOR_BOTH ? 4 * CROWDED : CROWDED)", "true"),
 ('as much as a connection carries, and no room beside (R253)', P, "(most < ROOM_FOR_BOTH ? most / 2 : most * 2 / 3)", "most"),
 ('others went first, for ever (R259)', P, "            if (++page.untold < (knows ? BELIEVED : never ? 2 : UNTOLD)) {", "            if (true) {"),
 ('one connection that says nothing, and the page is halved (R259)', P, "(knows ? BELIEVED : never ? 2 : UNTOLD)", "1"),
 ('a dozen connections that say nothing (R271)', P, "UNTOLD = 4", "UNTOLD = 4 * CROWDED"),
 ('after one page the larger one again (R271)', P, "CALM = 8, CALMEST = 64", "CALM = 1, CALMEST = 1"),
 ('the page that is cut is nobody\'s when two are waited for (R269)', A, "w == longest ? cut : 0", "waited.size() == 1 ? cut : 0"),
 ('the shortest is cut (R269)', A, "w.page.rows > longest.page.rows", "w.page.rows < longest.page.rows"),
 ('tgnet does not say again what it has said into the silence (R270)', N, "SAYS_IT_AGAIN = true", "SAYS_IT_AGAIN = false"),
 ('the engine\'s next connection does not wait for the decision (R253)', N, "WAITS = true", "WAITS = false"),
 ('the stickers make way one after the other (R251)', N, "TOGETHER = true", "TOGETHER = false"),
 # Since no two chats weigh the same here (R271), the model does not notice two that the unit tests do (core/tools/mutate.py): what fits is made smaller as well, and
 # the last connection counts, not the one that carried most.
 # Not listed any more: "the session is never given up (R253)". Since R259 the page becomes smaller before three connections have brought nothing, and the
 # model has no case left that needs the last resort, not even where the word that a page is not wanted always gets lost. In the app it stays, as a net:
 # emulator run 52396260756 (46 chats, and no more) had needed it.
 ('tgnet does not drop the answer to a page\'s old id (R253)', N, "DROPS_THE_OLD_ID = true", "DROPS_THE_OLD_ID = false"),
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
    ok = all(subprocess.run(['bash', os.path.join(w, 'tools/rotation-sim/chats.sh'), '60', row], capture_output=True).returncode == 0 for row in ('510', '750', '1000'))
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
