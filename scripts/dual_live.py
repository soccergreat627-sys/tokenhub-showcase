"""Bounded V17 live acceptance. Two isolated production-profile nodes, no failover.
Use py -3.12 -E -B scripts/dual_live.py --paid to make two rounds per provider.
Keys enter via a hidden prompt or stdin. Nothing in the report identifies a user or request.
Default --plan is offline. No supplier invoices are inferred from client-side observations.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from decimal import Decimal as D
from pathlib import Path
from uuid import uuid4
from collections import Counter
import getpass
import hashlib
import json
import math
import re
import sys
import threading
import time
import warnings

import live_support as live
from live_support import require, local, sql
from stream_resume_test import frames, http, resume, query, stream_id, DONE

GLM = 'glm-4-flashx-250414'
SPARK = 'spark-x2.6'
# Prices used as benchmark fixtures (CNY/million), not final supplier charges.
ROUTES = {
    GLM: ('https://open.bigmodel.cn/api/paas/v4', '0.1', '0.1', '0.15', '0.2'),
    SPARK: ('https://maas-api.cn-huabei-1.xf-yun.com/v2', '1.5', '6', '2', '8'),
}
PROMPT = 'List the integers from 1 to 100 separated by spaces. No introduction.'
LIMIT = 24
WAIT = 120
STAGES = [('plain',1),('control',1),('stop',2),('warm',4),('burst',32)]
MAX_CALLS = sum(n for _, n in STAGES)*2
STMT = """
SELECT JSON_OBJECT('rid',r.request_id,'uid',r.user_id,'status',r.state,'reason',r.state_reason,
 'src',r.usage_source,'rule',r.estimate_rule,'hold',cast(r.hold_amount as char),
 'node',r.instance_id,'due',timestampdiff(microsecond,'1970-01-01',r.settle_by) div 1000,
 'start',timestampdiff(microsecond,'1970-01-01',a.started_at) div 1000,
 'end',timestampdiff(microsecond,'1970-01-01',a.ended_at) div 1000,
 'stop',timestampdiff(microsecond,'1970-01-01',r.stop_at) div 1000,
 'settled',timestampdiff(microsecond,'1970-01-01',r.finished_at) div 1000,
 'attempt',a.state,'model',a.upstream_model,'aerr',a.error_type,'http',a.http_status,
 'p',a.prompt_tokens,'c',a.completion_tokens,'bpi',r.billed_input_tokens,'bpo',r.billed_output_tokens,
 'fallback_i',s.fallback_input,'fallback_o',s.fallback_output,'proof',s.evidence,
 'paid',cast(-l.amount as char),'buy',cast(a.cost as char),
 'task',a.provider_response_id,'booked',cast(b.exposure as char))
FROM requests r LEFT JOIN upstream_attempts a USING(request_id)
LEFT JOIN stop_settlements s ON s.attempt_id=a.attempt_id AND s.request_id=r.request_id
LEFT JOIN procurement_commitments b ON b.attempt_id=a.attempt_id
LEFT JOIN wallet_ledger l ON l.user_id=r.user_id AND l.entry_type='CHARGE' AND l.idem_key=concat('charge:',r.request_id)
ORDER BY r.id
"""


def config(a, b, env, keys):
    auth=local(a,'/api/session',dict(username='admin',password=env['ADMIN_INITIAL_PASSWORD']))['token']
    def admin(path,body=None,method=None):
        return local(a,'/api/admin/'+path,body,auth,method)
    local(b,'/api/session',token=auth)
    for _ in range(25):
        if admin('overview')['leased']==2:
            break
        time.sleep(.4)
    require(admin('overview')['leased']==2,'missing_peer')
    clients={}
    for i,model in enumerate(keys):
        base,bi,bo,si,so=ROUTES[model]
        pid=admin('providers',dict(name='supplier-'+str(i),baseUrl=base,apiKey=keys[model]))['id']
        admin(f'providers/{pid}/stream-policy',dict(cancellationMode='DISCONNECT',inputMeter='CONSERVATIVE'),'PATCH')
        mid=admin('models',dict(name=model,maxOutputTokens=64))['id']
        admin(f'models/{mid}/routes',dict(providerId=pid,upstreamModel=model,priority=1,
              costInputPerMillion=bi,costOutputPerMillion=bo))
        admin(f'models/{mid}/pricing',dict(inputPerMillion=si,outputPerMillion=so))
        wallets=[]
        for n in range(4):
            user=admin('users',dict(username=f'burn_{i}_{n}',role='MEMBER'))['id']
            admin(f'wallets/{user}/grants',dict(amount='1',idempotencyKey=f'seed-{user}'))
            key=admin(f'users/{user}/keys',dict(name='test',requireIdempotency=True))['key']
            wallets.append((user,key))
        clients[model]=wallets
    guard=admin('procurement')
    require(guard['enabled'] and not guard['days'] and D(guard['dailyPerProvider'])==D('0.05')
            and D(guard['perAttempt'])==D('0.0008'),'unbounded')
    return admin,clients


def standard_usage(value, cap):
    p=value['prompt_tokens']
    c=value['completion_tokens']
    require(type(p) is int and 0<p<1000 and type(c) is int and 0<c<=cap,'bad_usage')
    require(value.get('total_tokens',p+c)==p+c,'bad_total')
    return [p,c]


def single(a,b,model,who,stage,i,barrier):
    uid,key=who
    ref=str(uuid4())
    stream=stage!='plain'
    cap=(32 if stage=='stop' and model==SPARK else LIMIT) if stream else 12
    body=dict(model=model,messages=[dict(role='user',content=PROMPT if stream else 'Reply with OK.')],
              stream=stream,max_tokens=cap)
    headers={'Idempotency-Key':ref}
    if stream:
        body['stream_options']={'include_usage':True}
        headers['X-Stream-Ref']=ref
    result={'uid':uid,'stage':stage,'i':i,'cap':cap,'ok':False}
    try:
        barrier.wait(timeout=20)
        start=time.perf_counter()
        result['t0']=start
        millis=lambda:round(1000*(time.perf_counter()-start),2)
        with http(a,'/v1/chat/completions',key,body,headers,statuses=range(200,600),timeout=55) as res:
            result.update(status=res.status,rid=res.getheader('X-Request-Id'))
            if res.status!=200:
                error=json.loads(res.read(16384)).get('error',{}).get('code','')
                result['error']='http_'+str(res.status)+('_'+error if error in (
                    'gateway_busy','rate_limited','no_route','upstream_timeout','bad_response','upstream_error') else '')
                return result
            if not stream:
                plain=json.loads(res.read(16384))
                require(plain['choices'][0]['message']['content'].strip(),'plain_no_content')
                result.update(usage=standard_usage(plain['usage'],cap),latency=millis())
            else:
                rid=stream_id(res)
                prefix=[]
                for frame in frames(res):
                    prefix.append(frame)
                    if frame==DONE:
                        break
                    data=json.loads(frame)
                    if 'error' in data:
                        break
                    if 'ttft' not in result and any((choice.get('delta') or {}).get('content') for choice in data.get('choices',[])):
                        result['ttft']=millis()
                        if stage=='stop':
                            dest=b if i else a
                            before=millis()
                            accepted=query(dest,'/v1/streams/'+rid+'/stop',key,{})
                            result.update(accepted=accepted['accepted'],stop_ack_ms=round(millis()-before,2))
                            result['stop_peer']=bool(i)
                            result['first_index']=len(prefix)
                        elif stage in ('warm','burst'):
                            break
        if not stream:
            with http(b,'/v1/chat/completions',key,body,headers,statuses=range(200,600)) as replay:
                require(replay.status==409 and replay.getheader('X-Request-Id')==result['rid'] and
                        json.loads(replay.read())['error']['code']=='duplicate_idempotency_key','duplicate_post')
                result['duplicate']=True
        else:
            require('ttft' in result,'missing_text')
            events=prefix
            if stage in ('warm','burst'):
                tail=resume(b,key,rid,len(prefix),ref=ref,sdk=True,timeout=55)
                require(tail,'no_suffix')
                events=prefix+tail
                result['resumed']=True
            result.update(latency=millis(),t1=time.perf_counter())
            require(resume(b,key,rid,0,sdk=True,timeout=40)==events,'replay_mismatch')
            require(not resume(a,key,rid,len(events),sdk=True),'extra_data')
            result['replayed']=True
            pieces=[json.loads(frame) for frame in events if frame!=DONE]
            result['reasoning_frames']=sum(bool((c.get('delta') or {}).get('reasoning_content')) for f in pieces
                                           for c in f.get('choices',[]))
            require(not result['reasoning_frames'],'unexpected_reasoning')
            if result.get('accepted'):
                require(pieces[-1].get('error',{}).get('code')=='client_stop' and DONE not in events,'bad_stop')
                result['tail_frames']=sum(bool((c.get('delta') or {}).get('content'))
                    for f in pieces[result['first_index']:] for c in f.get('choices',[]))
            else:
                require(events[-1]==DONE and not any('error' in p for p in pieces),'bad_done')
                endings=[c['finish_reason'] for p in pieces for c in p.get('choices',[]) if c.get('finish_reason')]
                require(endings in (['stop'],['length']),'bad_finish')
                receipts=[p['usage'] for p in pieces if p.get('usage')]
                require(len(receipts)==1,'missing_or_multiple_usage')
                result.update(usage=standard_usage(receipts[0],cap),finish=endings[0])
        result['ok']=True
    except Exception as e:
        result['error']=live.failure(e)
    return result


def stage(a,b,model,clients,lap,kind,n):
    gate=threading.Barrier(n)
    def call(i):
        origin,peer=(a,b) if (i+i//4+lap)%2 else (b,a)
        return single(origin,peer,model,clients[(i+lap-1)%4],kind,i,gate)
    with ThreadPoolExecutor(n) as pool:
        return list(pool.map(call,range(n)))


def peak(pairs):
    value=high=0
    for _,d in sorted([(begin,1) for begin,end in pairs if end>begin]+[(end,-1) for begin,end in pairs if end>begin]):
        value+=d
        high=max(high,value)
    return high


def summary(rows,matched=None):
    total=len(rows)
    data=dict(n=total,success=sum(x['ok'] for x in rows),
              errors=dict(Counter(x['error'] for x in rows if x.get('error'))))
    for field in ('ttft','latency'):
        times=sorted(x[field] for x in rows if x['ok'] and field in x)
        if times:
            data[field+'_ms']={k:times[math.ceil(len(times)*q)-1] for k,q in [('p50',.5),('p95',.95),('max',1)]}
    if rows and all('t1' in x for x in rows):
        data.update(client_peak=peak([(x['t0'],x['t1']) for x in rows]),
                    through_replay_seconds=round(max(x['t1'] for x in rows)-min(x['t0'] for x in rows),3))
    if matched:
        timings=[(m['start'],m['end']) for m in matched if m and m['start'] and m['end']]
        nodes={m['node'] for m in matched if m and m['node']}
        peaks=sorted(peak([(m['start'],m['end']) for m in matched
                           if m and m['node']==node and m['start'] and m['end']]) for node in nodes)
        data.update(attempt_peak=peak(timings),node_peaks=peaks,upstream_status=dict(Counter(str(m['http']) for m in matched if m)))
    return data


def snapshot(db):
    return [json.loads(row) for row in sql(db,STMT)]


def quote(p,c,si,so):
    return (D(si)*p+D(so)*c)/1000000


def check_charge(x,t):
    model=x['model']
    _,bi,bo,si,so=ROUTES[model]
    require(t['uid']==x['uid'] and t['model']==model and t['status']=='SUCCEEDED','wrong_owner_or_state')
    if x.get('accepted'):
        require(t['reason']=='CLIENT_STOP' and t['stop'] is not None and t['attempt']=='UNKNOWN'
                and t['aerr']=='CLIENT_STOP','not_stopped')
        if t['rule']=='STOP_RECEIPT':
            require(t['src']=='REPORTED' and t['proof']=='RECEIPT' and t['buy'] is not None
                    and t['http']==200,'invalid_receipt')
            p,c=t['p'],t['c']
        else:
            require(t['src']=='ESTIMATED' and t['proof'] is None and
                    t['rule']==('STOP_BPE' if model==GLM else 'STOP_TEXT'),'invalid_fallback')
            require(t['settled']>=t['due']>=t['stop']+WAIT*1000-5 and x.get('pending'),'premature_debit')
            p,c=t['fallback_i'],t['fallback_o']
        require([p,c]==[t['bpi'],t['bpo']] and p>=0 and 0<c<=x['cap'],'wrong_stop_counts')
    else:
        p,c=x['usage']
        require(t['attempt']=='COMPLETED' and t['http']==200 and t['src']=='REPORTED' and
                t['reason']==('OUTPUT_LIMIT' if x.get('finish')=='length' else None) and t['buy'] is not None and
                [p,c]==[t['p'],t['c']],'wrong_receipt')
    if t['buy'] is not None:
        require(D(t['buy'])==quote(t['p'],t['c'],bi,bo),'wrong_purchase_price')
    require(t['paid'] is not None and D(t['paid'])==quote(p,c,si,so),'wrong_retail_price')
    require(0<D(t['paid'])<=D(t['hold']),'invalid_hold')


def audit(db,admin,clients,rows,report):
    until=time.monotonic()+WAIT+40
    last=None
    while True:
        pending=int(sql(db,"select count(*) from requests where state not in ('SUCCEEDED','FAILED')")[0])
        remaining=math.ceil(until-time.monotonic())
        if pending!=last:
            print('unsettled',pending,flush=True)
            last=pending
        if not pending or remaining<=0:
            break
        time.sleep(2)
    dbrows=snapshot(db)
    indexed={t['rid']:t for t in dbrows}
    issues=Counter()
    def expect(ok,name):
        if not ok:
            issues[name]+=1
    expect(not pending,'unsettled')
    counts={}
    for table in ('requests','upstream_attempts','procurement_commitments','wallet_ledger'):
        where=" where entry_type='CHARGE'" if table=='wallet_ledger' else ''
        counts[table]=int(sql(db,'select count(*) from '+table+where)[0])
    expect(set(counts.values())=={len(rows)} and len(indexed)==len(dbrows)==len(rows)
           and set(indexed)=={r.get('rid') for r in rows},'multiplicity')
    report['counts']=counts
    report['models']={}
    for model,people in clients.items():
        xs=[r for r in rows if r['model']==model]
        ts=[t for t in dbrows if t['model']==model]
        stops=[]
        for r in xs:
            t=indexed.get(r.get('rid'))
            if not r['ok'] or not t:
                issues['missing_or_failed']+=1
                continue
            try:
                check_charge(r,t)
            except Exception as exc:
                issues[live.failure(exc)]+=1
            if r['stage']=='stop':
                stops.append(dict(lap=r['lap'],peer=r.get('stop_peer'),accepted=r.get('accepted'),
                    ack_ms=r.get('stop_ack_ms'),tail_frames=r.get('tail_frames'),initial_freeze=r.get('pending'),
                    delay_ms=t['settled']-t['stop'] if t['settled'] and t['stop'] else None,
                    rule=t['rule'],input=t['bpi'],output=t['bpo'],debit=t['paid']))
        for uid,_ in people:
            wallet=admin(f'wallets/{uid}')
            total=sum(D(t['paid'] or 0) for t in dbrows if t['uid']==uid)
            expect(D(wallet['reserved'])==0 and D(wallet['balance'])==1-total,'wallet_drift')
        def add(field):
            return sum(bool(x.get(field)) for x in xs)
        report['models'][model]=dict(requests=len(xs),ok=add('ok'),resume=add('resumed'),replay=add('replayed'),
            duplicates_rejected=add('duplicate'),stopped=add('accepted'),stops=stops,
            receipt_tokens=[sum(t[k] or 0 for t in ts if t['src']=='REPORTED') for k in ('p','c')],
            sources=dict(Counter(t['src'] or 'none' for t in ts)),
            attempts=dict(Counter(t['attempt'] or 'none' for t in ts)),
            finishes=dict(Counter(r['finish'] for r in xs if r.get('finish'))),
            debited=str(sum(D(t['paid'] or 0) for t in ts)),
            priced_cost=str(sum(D(t['buy'] or 0) for t in ts)),unknown_costs=sum(t['buy'] is None for t in ts))
        expect(len(xs)==MAX_CALLS and add('ok')==MAX_CALLS and add('resumed')==72 and add('replayed')==78
               and add('duplicate')==2 and add('accepted')==4,'coverage')
    report['reconciled']=admin('reconciliation')['ok']
    expect(report['reconciled'],'reconciliation')
    report['issues']=dict(issues)
    require(not issues,'audit_failed')


def run(keys,jar,work,report):
    env,a,b=live.environment()
    env.update(TOKENHUB_DB_POOL='32',TOKENHUB_ALLOWED_PROVIDER_HOSTS='open.bigmodel.cn,maas-api.cn-huabei-1.xf-yun.com',
               PROCUREMENT_DAILY_PER_PROVIDER='0.05',PROCUREMENT_PER_ATTEMPT='0.0008',
               SPRING_APPLICATION_JSON=json.dumps({'tokenhub.upstream.spark-slots':8,
                   'tokenhub.upstream.spark-text-only':True,'tokenhub.settlement.wait-seconds':WAIT}))
    with ExitStack() as stack:
        db,_=live.isolated_services(stack,env)
        for port in (a,b):
            live.boot(stack,work,jar,env,port)
            print('node ready',flush=True)
        admin,clients=config(a,b,env,keys)
        require(sql(db,"select count(*) from providers where api_key like 'enc:v1:%'")==[str(len(keys))],'secret_storage')
        require(not snapshot(db),'nonempty_database')
        records=[]
        blocked=set()
        for lap in (1,2):
            for model in keys:
                if model in blocked:
                    continue
                for kind,n in STAGES:
                    batch=stage(a,b,model,clients[model],lap,kind,n)
                    records.extend(batch)
                    index={t['rid']:t for t in snapshot(db)}
                    matched=[index.get(r.get('rid')) for r in batch]
                    for x,t in zip(batch,matched):
                        x.update(model=model,lap=lap)
                        if kind=='stop' and t:
                            x['pending']=(t['status']=='IN_FLIGHT' and t['reason']=='AWAITING_USAGE' and
                                          t['paid'] is None and D(admin(f"wallets/{x['uid']}")['reserved'])>=D(t['hold'])>0)
                    result=summary(batch,matched)
                    result.update(lap=lap,model=model,stage=kind)
                    if kind=='stop':
                        result.update(accepted=sum(bool(x.get('accepted')) for x in batch),
                                      waiting=sum(bool(x.get('pending')) for x in batch))
                    if result['success']!=n:
                        result['diagnostic']=dict(Counter(str((t['status'],t['reason'],t['aerr'],t['http']))
                            for t in matched if t))
                        blocked.add(model)
                    report['waves'].append(result)
                    print(json.dumps(result),flush=True)
                    if model in blocked:
                        break
        audit(db,admin,clients,records,report)
        for w in report['waves']:
            if w['stage']=='burst':
                require(w['client_peak']==32,'insufficient_overlap')
                if w['model']==SPARK:
                    require(0<w['attempt_peak']<=16 and len(w['node_peaks'])==2 and max(w['node_peaks'])<=8,'spark_limit')


def main():
    parser=argparse.ArgumentParser()
    action=parser.add_mutually_exclusive_group()
    action.add_argument('--paid',action='store_true',help='Run paid traffic against the selected real providers.')
    action.add_argument('--plan',action='store_true',help='Show the offline plan only (default).')
    parser.add_argument('--provider',choices=['both','glm','spark'],default='both')
    args=parser.parse_args()
    selected=[m for m,key in zip(ROUTES,['glm','spark']) if args.provider in ('both',key)]
    print('Selected:',', '.join(selected))
    print('Per model:',MAX_CALLS,'upstream calls maximum, 2 rounds',STAGES,flush=True)
    if not args.paid:
        return 0
    require(__debug__,'assertions_disabled')
    work=live.ROOT/'target'/('v17-paid-'+uuid4().hex[:12])
    work.mkdir()
    jar=work/'gateway.jar'
    jar.write_bytes((live.ROOT/'target'/'tokenhub-0.0.1-SNAPSHOT.jar').read_bytes())
    print(work.name,flush=True)
    report=dict(started=live.utc(),jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
                passed=False,waves=[],supplier_invoice=False,wait_seconds=WAIT)
    try:
        if sys.stdin.isatty():
            warnings.simplefilter('error',getpass.GetPassWarning)
            keys={m:getpass.getpass(m+' API key: ') for m in selected}
        else:
            secrets=json.load(sys.stdin)
            require(type(secrets)==list and len(secrets)==2,'invalid_stdin')
            keys={m:k for m,k in zip(ROUTES,secrets) if m in selected}
        require(all(isinstance(k,str) and re.fullmatch(r'[a-zA-Z0-9._-]{12,256}',k) for k in keys.values()),'invalid_secret')
        run(keys,jar,work,report)
        report['passed']=True
    except Exception as exc:
        import traceback
        report['failure']=live.failure(exc)
        report['at']=[(Path(x.filename).name,x.lineno,x.name) for x in traceback.extract_tb(exc.__traceback__)[-5:]]
    jar.unlink(missing_ok=True)
    report['ended']=live.utc()
    (work/'summary.json').write_text(json.dumps(report,indent=2),encoding='utf-8')
    print({k:v for k,v in report.items() if k in ('passed','issues','failure','at','counts')})
    return int(not report['passed'])


if __name__=='__main__':
    sys.exit(main())
