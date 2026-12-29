"""The minutes after a start behind the filter measured in Iran: how many connections are lost, and which long answers come.
A connection lets 32 to 45 packets of the client through; an answer of n bytes takes n/2900 of them, a request or a sign of life one. The server keeps what has
not arrived whole, and sends it first over the next connection, in no order. Something small that the user asks for every 20 s: how long does it take?

A rough model, made to choose the rule of ConnectionsManagerEngine.cpp, engineMakeWay (REVIEW R251): "one by one" is what was there before.
Usage: python3 -I after_a_start.py"""
import random, statistics, sys
BIG=[190,158,139,105,99,71,54]; OTHER=[95,25,12]
def run(seed, rule, minutes=10, bps=100):
    r=random.Random(seed); t=0.0; pend=[{'kb':k,'st':True,'cuts':0,'held':0,'at':0.0,'since':0.0} for k in BIG]+[{'kb':k,'st':False,'cuts':0,'held':0,'at':0.0,'since':0.0} for k in OTHER]
    got=[]; lost=[]; carried=[]; user=[]; waits=[]; next_user=20.0+r.random()*20; began=0.0; prev_began=0.0
    while t<minutes*60:
        budget=r.randint(32,45)-5; began=t; carr=0; cutin=None; t+=0.6
        while True:
            # what is ready now
            ready=[p for p in pend if p['at']<=t]
            for p in ready:
                if p['since'] is None or p['since']<p['at']: p['since']=max(p['at'],t)
            while next_user<=t: user.append(next_user); next_user+=20
            if user:                                                      # small, and it comes in between
                budget-=2
                if budget<=0: break
                # behind what the server is sending at that moment: at most one long answer
                waits+= [t+0.5-u for u in user]; user=[]; t+=0.5; continue
            if ready:
                p=r.choice(ready); need=p['kb']*1000/2900+1
                if need>budget:
                    carr+=budget*2.9; cutin=p; t+=budget*2.9/bps; budget=0; break
                budget-=need; carr+=p['kb']; t+=p['kb']/bps; p['got']=t; got.append(p['kb']); pend.remove(p); continue
            nxt=min([p['at'] for p in pend if p['at']>t]+[next_user,t+19]); 
            budget-=1
            if budget<=0: break
            t=nxt
            if t>=minutes*60: break
        if t>=minutes*60: break
        lost.append(t); carried=(carried+[carr])[-8:]
        t0=t; t+=5.0                                                      # until the silence is noticed
        n=len(lost); avg=sum(carried)/len(carried); most=max(carried)
        if n>=2:
            if rule!='one by one':
                k=0
                for p in sorted([p for p in pend if p['st'] and p['at']<=t0 and p['since']<began],key=lambda p:p['kb']):
                    p['at']=t+min(600,60*2**min(p['held'],6))+(10*k if rule=='staggered' else 0); p['held']+=1; p['cuts']=0; k+=1
            if cutin is not None and cutin['at']<=t0:
                p=cutin; p['cuts']+=1
                need=1 if p['held']>0 or (rule!='one by one' and p['st']) else 3 if p['kb']<=most else 2
                if p['cuts']>=need: p['at']=t+min(600,60*2**min(p['held'],6)); p['held']+=1; p['cuts']=0
    return lost,got,waits
for rule in ('one by one','together','staggered'):
    R=[run(s,rule) for s in range(400)]
    def losses(a,b): return statistics.mean(sum(1 for x in l if a<=x<b) for l,g,w in R)
    w=[x for l,g,ww in R for x in ww]
    print('%-11s lost connections: first 2 min %.1f, next 3 min %.1f, next 5 min %.1f | long answers there after 10 min: %.1f of 10 (54 KB %d%%, 71 %d%%, 95 %d%%, 99 %d%%, 105 %d%%, 139 %d%%) | the user waits %.1f s in the median, %.1f at 95%%'%(rule,losses(0,120),losses(120,300),losses(300,600),
      statistics.mean(len(g) for l,g,ww in R),*[100*sum(k in g for l,g,ww in R)//len(R) for k in (54,71,95,99,105,139)],statistics.median(w),sorted(w)[int(.95*len(w))]))
