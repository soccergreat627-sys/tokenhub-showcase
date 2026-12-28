"""Test both sides of delayed settlement on localhost. Only stream_tester's demo wallet is used."""
from contextlib import ExitStack
from decimal import Decimal
import json
import time
import uuid
from pathlib import Path
from stream_resume_test import FIRST, PEER, MOCK, http, query, frames, stream_id, resume, receipt


def check():
    config=Path(__file__).resolve().parents[1]/'deploy'
    passwords=dict(l.split('=',1) for l in (config/'demo.env').read_text('ascii').splitlines() if '=' in l)
    with ExitStack() as stack:
        def login(name, field):
            t=query(FIRST,'/api/session',body=dict(username=name,password=passwords[field]))['token']
            stack.callback(query,FIRST,'/api/session',t,method='DELETE',statuses=(204,))
            return t
        member=login('stream_tester','DEMO_TEST_PASSWORD')
        admin=login('admin','ADMIN_INITIAL_PASSWORD')
        def ops(path,body=None):
            return query(PEER,'/api/admin/'+path,admin,body)
        model,=[m for m in ops('models?includeFixtures=true') if m['name']=='demo-deferred']
        route,=model['routes']
        provider,=[p for p in ops('providers?includeFixtures=true') if p['id']==route['providerId']]
        assert provider['baseUrl']=='http://localhost:19001/v1' and route['upstreamModel']=='mock-small'
        assert provider['inputMeter']=='CONSERVATIVE'
        key=(config/'runtime/test.key').read_text('ascii').strip()
        for exact in (True,False):
            ref=str(uuid.uuid4())
            with http(FIRST,'/v1/chat/completions',key,dict(model='demo-deferred',stream=True,max_tokens=96,
                    messages=[dict(role='user',content='seed')]),{'X-Stream-Ref':ref,'Idempotency-Key':ref}) as s:
                rid=stream_id(s)
                events=[]
                for frame in frames(s):
                    events.append(frame)
                    if len(events)==5:
                        ack=query(PEER,'/v1/streams/'+rid+'/stop',key,{})
                        assert ack==dict(accepted=True,phase='STOPPING')
            assert json.loads(events[-1])['error']['code']=='client_stop'
            assert resume(PEER,key,rid,sdk=True)==events
            current=query(FIRST,'/api/me/requests/'+rid,member)
            assert current['reason']=='AWAITING_USAGE' and current['settleBy'] and current['charged'] is None
            assert Decimal(current['reserved'])==Decimal(current['holdAmount'])>0
            if exact:
                for _ in range(25):
                    truth=[s for s in query(MOCK,'/truth') if s['requestId']==rid]
                    if truth:break
                    time.sleep(.1)
                t,=truth
                amount=Decimal(t['promptTokens']+2*t['completionTokens'])/2000000
                data=dict(attemptId=t['attemptId'],model='mock-small',providerResponseId=json.loads(events[0])['id'],
                        promptTokens=t['promptTokens'],completionTokens=t['completionTokens'],amount=format(amount,'f'))
                path='reconciliation/stop-usage'
                query(FIRST,'/api/admin/'+path,member,data,statuses=(403,))
                assert ops(path,data)==dict(accepted=True,replayed=False)
                assert ops(path,data)==dict(accepted=True,replayed=True)
            final=receipt(member,rid,timeout=22)
            assert final['estimateRule']==('STOP_STATEMENT' if exact else 'STOP_TEXT')
            if exact:
                assert (final['inputTokens'],final['outputTokens'])==(t['promptTokens'],t['completionTokens'])
            assert Decimal(final['reserved'])==0 and Decimal(final['balance'])==Decimal(current['balance'])-Decimal(final['charged'])
            assert resume(PEER,key,rid,sdk=True)==events
            assert ops('reconciliation')['ok']
            print('PASS',final['estimateRule'], 'replay and debit',final['charged'], flush=True)


if __name__=='__main__':
    if not __debug__:
        raise RuntimeError('assertions required')
    check()
