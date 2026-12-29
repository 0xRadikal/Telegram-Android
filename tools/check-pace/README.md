# How many proxy checks at once (REVIEW R189)

`model.py` simulates the app's checks on one link that they share, with the costs measured in the network lab, and compares
the old rule (always 8 at once) with the rule of `CheckPace.java`:

    python3 -I model.py

`alike.py` replays random runs of checks through both the model's rule and the Java class, and fails at the first step where
they differ. Run it after any change to either:

    python3 alike.py            # needs a JDK

How close the model is (emulator run 50910221353, 100 working proxies, 8 at once): EDGE took 59 s with a median answer of 2.9 s,
the model says 55 s and 2.8 s; on GPRS the app called 63 of 100 Unavailable with a median of 6.7 s, the model says 97 and 5.4 s,
so it is harsher than the emulator there. A fake-TLS check moves about three times the bytes of a plain one: the first version
of the rule counted them alike, and in run 50920962642 (GPRS) 12 of the list's 34 fake-TLS proxies still failed, and none of the
other 66.

What the rule costs: on GPRS with 30 to 60% blocked proxies a whole list takes about twice as long (146 to 326 s, 196 to 444 s),
while the first working proxy is found as soon as before. On broadband and on Iran's filtering nothing changes.

## A link that was quick a moment ago (REVIEW R210)

A quick answer proves the link for three minutes, so that silence is taken for what it nearly always is: blocked proxies. But a
phone may fall back from LTE to GPRS in those three minutes, and Android calls both "mobile data". The second table of
`model.py` is about lists that had been checked before:

- With a proof that is out of date, 41 to 70% of the working proxies were called Unavailable on GPRS; the app itself did so
  with 60 of 60 in the event simulator (`the-link-has-just-become-slow`) and 16 of 100 on an emulator (run 51465083928). Now
  four signs against it, silence of a proxy that had answered the last time or an answer near the engine's limit, put the
  proof in doubt, and the proxy that gave it is asked once more. On GPRS it cannot answer within 1.2 s, and the proof is
  over: 0 to 7%. On a good link it does, and a list
  that has just been blocked is checked as quickly as before.
- Without any proof it was 19 to 21%, since the dead ones go last (R205): the second tries of working proxies came behind them,
  when their silence had just brought the pace up again. Now the dead ones go after those second tries: 0 to 3%.

Other rules looked as good, and each was worse in a case that the first tables did not show:

- silence of known dead proxies never counts: a list marked dead by mistake would stay dead on GPRS (0 to 97% wrong)
- six slow answers in a row end the proof: lists with throttled proxies take 153 to 401 s
- any eight silences end it: in a new list with 95% blocked proxies the first working one comes after 33 s instead of 21
- four silences in a row put it in doubt, and any answer begins the count again: right in the model, where hardly anything
  answers on such a link; on the emulator late answers came in between, and the question was never asked (run 51471417858)
- eight silences of proxies that had worked end it, and nobody is asked: right in the model, but a blocked list in front of a
  user whose Telegram was connected through another one was checked two at a time (emulator run 51466465086)

## More than one question (REVIEW R250)

Since round 22 a check asks further questions over the same connection, because one answer does not show that it lasts. Each is
280 bytes up and 150 down (emulator run 52385661764), so a check of five questions moves twice the bytes of one. On EDGE, where a
single check is answered in 1.4 s, that answer still "proved" a quick link, and eight at once were too many: 26 of 99 working
proxies were called Unavailable in that run, whose link other apps used as well. The third table of `model.py` has it:

| EDGE, all proxies work | one question, quick is 1.5 s | always five, 1.5 s | three where the first answer takes over 1 s, 1.2 s |
|---|---|---|---|
| Telegram's own traffic beside | 58 s, 0.0% wrong | 101 s, 1.6% | 81 s, 0.0% |
| and that of other apps | 67 s, 2.0% | 114 s, 4.9% | 90 s, 0.7% |

On broadband, on satellite links and in lists full of dead proxies the three take the same time but for a few seconds. A limit of
1.0 s was no better, and lists with 30 to 60% dead proxies took half as long again on EDGE: no answer proved the link any more.

One quick answer may be luck. In run 52429535885 another app loaded something for a while; a slow answer halved the pace, one quick one
brought eight at once back, and 13 of 100 working proxies were called Unavailable. So where a slow answer has lowered the pace in the
last three minutes, half of the last eight have to be quick (within 1.5 s). With traffic that comes and goes (4.5 KB a second, for 20 to
60 s) that is 1.3% wrong instead of 3.0%, and takes no longer; elsewhere nothing changes.
