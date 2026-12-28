"""Verify the production profile and key lifecycle locally without contacting providers.

Run after packaging the gateway. Uses disposable local Docker services with
random ports and random credentials. No Chat Completions request is made.
"""
from contextlib import ExitStack
from pathlib import Path
from secrets import token_hex
from tempfile import TemporaryDirectory
from urllib.parse import urlparse
import os
import shutil
import live_support as live

CATALOG = [
    ('GLM', 'https://open.bigmodel.cn/api/paas/v4', 'glm-4-flashx-250414'),
    ('Bailian', 'https://dashscope.aliyuncs.com/compatible-mode/v1', 'qwen-flash'),
    ('Spark', 'https://maas-api.cn-huabei-1.xf-yun.com/v2', 'spark-x2.6')
]


def main():
    if not __debug__:
        raise RuntimeError('Run without -O')
    if os.name != 'nt' or shutil.which('docker'):
        live.DOCKER = ['docker']
    env,port,_ = live.environment()
    env['TOKENHUB_ALLOWED_PROVIDER_HOSTS'] = ','.join(urlparse(url).hostname for _,url,_ in CATALOG)
    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        jar = work / 'gateway.jar'
        shutil.copyfile(live.ROOT/'target'/'tokenhub-0.0.1-SNAPSHOT.jar',jar)
        db,_ = live.isolated_services(stack,env)
        live.boot(stack,work,jar,env,port)

        def login(name,password):
            session = live.local(port,'/api/session',{'username':name,'password':password})
            assert session['localSimulation'] is False
            return session['token']

        admin_token = login('admin',env['ADMIN_INITIAL_PASSWORD'])

        def admin(path,data=None,method=None):
            return live.local(port,'/api/admin/'+path,data,admin_token,method)

        def denied(status,fn,*args,**kwargs):
            try:
                fn(*args,**kwargs)
            except RuntimeError as ex:
                if str(ex)=='local_http_'+str(status):
                    return
                raise
            raise AssertionError('Unexpected authorization')

        denied(404,live.local,port,'/swagger-ui/index.html')
        denied(403,live.local,port,'/api/me/keys',token=admin_token)
        assert not admin('providers') and not admin('models')
        for name,url,model in CATALOG:
            dummy=token_hex(24)
            created=admin('providers',dict(name=name,baseUrl=url,apiKey=dummy))
            assert dummy not in str(created) and not created['localSimulation']
            pid=created['id']
            admin(f'providers/{pid}/stream-policy',dict(cancellationMode='DISCONNECT',inputMeter='CONSERVATIVE'),'PATCH')
            mid=admin('models',dict(name=model,maxOutputTokens=1024))['id']
            admin(f'models/{mid}/routes',dict(providerId=pid,upstreamModel=model,priority=10,costInputPerMillion='1',costOutputPerMillion='2'))
            admin(f'models/{mid}/pricing',dict(inputPerMillion='2',outputPerMillion='3'))
        assert len(admin('providers'))==3 and all(m['supportsStreaming'] for m in admin('models'))
        assert live.sql(db,"select count(*) from providers where api_key like 'enc:v1:%'")==['3']
        print('PASS production profile, three HTTPS configurations, encrypted dummy credentials, Swagger disabled')
        uid=admin('users',dict(username='member_smoke',role='MEMBER'))['id']
        pwd=token_hex(24)
        admin(f'users/{uid}/password',dict(password=pwd),'PUT')
        issued=admin(f'users/{uid}/keys',dict(name='admin-issued'))
        member=login('member_smoke',pwd)
        denied(403,live.local,port,'/api/admin/providers',token=member)
        own=live.local(port,'/api/me/keys',dict(name='self-service'),member)
        keys=live.local(port,'/api/me/keys',token=member)
        assert len(keys)==2 and all('key' not in k for k in keys)
        for k in (issued,own):
            models=live.local(port,'/v1/models',token=k['key'])['data']
            assert {m['id'] for m in models}=={v[2] for v in CATALOG}
            assert not any(m['localSimulation'] for m in models)
        live.local(port,'/api/me/keys/'+str(own['id']),token=member,method='DELETE')
        denied(401,live.local,port,'/v1/models',token=own['key'])
        assert len(live.local(port,'/v1/models',token=issued['key'])['data'])==3
        assert live.sql(db,'select count(*) from requests')==['0']
        print('PASS member isolation, issuance, revocation, no generation requests')


if __name__=='__main__':
    main()
