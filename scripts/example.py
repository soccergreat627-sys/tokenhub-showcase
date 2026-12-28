"""A text-only streaming client for the bundled local demo. Python standard library."""
import json
import uuid
from http.client import HTTPConnection
from pathlib import Path

def main():
    key=(Path(__file__).resolve().parents[1]/'deploy/runtime/member.key').read_text('ascii').strip()
    ref=str(uuid.uuid4())
    headers={'Content-Type':'application/json','Authorization':'Bearer '+key,
             'Idempotency-Key':ref,'X-Stream-Ref':ref}
    body={'model':'qwen-flash','stream':True,'max_tokens':96,
          'stream_options':{'include_usage':True},
          'messages':[{'role':'user','content':'解释一下什么是 SSE'}]}
    conn=HTTPConnection('127.0.0.1',28086,timeout=30)
    try:
        conn.request('GET','/v1/models',headers={'Authorization':'Bearer '+key})
        result=conn.getresponse()
        if result.status!=200 or not any(m['id']==body['model'] and m.get('localSimulation') is True
                                          for m in json.loads(result.read())['data']):
            raise SystemExit('This example requires the bundled local simulation.')
        conn.request('POST','/v1/chat/completions',json.dumps(body),headers)
        response=conn.getresponse()
        if response.status!=200:
            raise SystemExit('Request failed with HTTP '+str(response.status))
        print('Request',response.getheader('X-Request-Id'))
        for line in response:
            if not line.startswith(b'data:'):
                continue
            data=line[5:].strip()
            if data==b'[DONE]':
                print('\n[DONE]')
                return
            event=json.loads(data)
            if event.get('error'):
                raise SystemExit(event['error'].get('code','stream error'))
            for choice in event.get('choices',[]):
                print(choice.get('delta',{}).get('content') or '',end='',flush=True)
            if event.get('usage'):
                print('\nUsage',event['usage'])
        raise SystemExit('Incomplete stream. Resume the same request instead of posting again.')
    finally:
        conn.close()

if __name__=='__main__':
    main()
