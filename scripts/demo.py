"""Local teaching stack. Credentials and databases are separate from the development project."""
import base64
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'deploy/runtime'
CONFIG = ROOT / 'deploy/demo.env'
BASE = 'http://127.0.0.1:28086'
WSL = ['wsl.exe', '-d', 'Ubuntu', '-u', 'root', '--'] if os.name == 'nt' and not shutil.which('docker') else []
COMPOSE = WSL + ['docker', 'compose', '--env-file', 'deploy/demo.env', '-f', 'deploy/compose.demo.yml']
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def config():
    if not CONFIG.exists():
        with CONFIG.open('x', encoding='ascii') as f:
            for name in ['DEMO_DB_PASSWORD', 'ADMIN_INITIAL_PASSWORD', 'DEMO_MEMBER_PASSWORD']:
                print(name + '=' + secrets.token_hex(16), file=f)
            print('PROVIDER_MASTER_KEY=' + base64.b64encode(secrets.token_bytes(32)).decode(), file=f)
    values = dict(line.split('=', 1) for line in CONFIG.read_text('ascii').splitlines() if line)
    if 'DEMO_TEST_PASSWORD' not in values:
        values['DEMO_TEST_PASSWORD'] = secrets.token_hex(16)
        with CONFIG.open('a', encoding='ascii') as f:
            print('\nDEMO_TEST_PASSWORD=' + values['DEMO_TEST_PASSWORD'], file=f)
    return values


def request(path, data=None, token=None, method=None):
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    url = path if path.startswith('http://127.0.0.1:') else BASE + path
    body = None if data is None else json.dumps(data).encode()
    with opener.open(urllib.request.Request(url, body, headers, method=method), timeout=10) as res:
        text = res.read()
        return json.loads(text) if text else None


def verify_peer_session(first, peer, token):
    """Exercise the real session filter and one read-only history query on both nodes before traffic."""
    start = time.monotonic()
    profile = request(first + '/api/session',token=token)
    if not profile.get('username') or profile.get('role') != 'MEMBER':
        raise RuntimeError('member readiness requires a member session')
    remote = request(peer + '/api/session',token=token)
    if remote != profile:
        raise RuntimeError('session identity differs across gateways')
    for base in (first,peer):
        if not isinstance(request(base + '/api/me/requests',token=token),list):
            raise RuntimeError('member history unavailable')
    return dict(sharedIdentity=True,historyNodes=2,elapsedMs=round((time.monotonic()-start)*1000,2))


# Synthetic wallet and supplier rates, in credits per million. No vendor keys or
# public endpoints belong in the local stack, even when the shell has credentials.
LOCAL_URL = 'http://localhost:19001/v1'
CHANNELS = {
    'glm-4-flashx-250414': '智谱 AI · 本机模拟',
    'qwen-flash': '阿里云百炼 · 本机模拟',
    'spark-x2.6': '讯飞星火 · 本机模拟',
}
FIXTURES = {
    'demo-chat': ['mock-small'], 'demo-deferred': ['mock-small'], 'demo-cut': ['mock-cut'],
    'demo-stall': ['mock-stall'], 'demo-nousage': ['mock-nousage'],
    'demo-failover': ['mock-500', 'mock-small'], 'demo-mute': ['mock-mute', 'mock-small'],
    'demo-slow': ['mock-slow', 'mock-small'],
}


def install_catalog(admin):
    """Extend existing volumes in place. Resume interrupted setup without resetting operator changes."""
    providers = {p['name']: p for p in admin('providers?includeFixtures=true')}
    models = {m['name']: m for m in admin('models?includeFixtures=true')}
    routed = {r['providerId'] for model in models.values() for r in model['routes']}
    for name in (*CHANNELS.values(), 'sandbox-a', 'sandbox-b', 'sandbox-deferred'):
        if name not in providers:
            providers[name] = admin('providers', {'name': name, 'baseUrl': LOCAL_URL})
        provider = providers[name]
        if provider['baseUrl'] != LOCAL_URL:
            raise RuntimeError('Cannot seed a local channel over a non-local provider: ' + name)
        if (provider['cancellationMode'] == 'UNVERIFIED' and provider['inputMeter'] == 'CONSERVATIVE'
                and (provider['id'] not in routed or (name.startswith('sandbox-')
                     and not (RUNTIME / 'stream-policy.ready').exists()))):
            meter = 'CONSERVATIVE' if name == 'sandbox-deferred' else 'MOCK_UTF8'
            admin(f"providers/{provider['id']}/stream-policy",
                  {'cancellationMode': 'DISCONNECT', 'inputMeter': meter}, 'PATCH')

    routes = {model: [(provider, model)] for model, provider in CHANNELS.items()}
    local_ids = {p['id'] for p in providers.values() if p['baseUrl'] == LOCAL_URL}
    for model, targets in FIXTURES.items():
        names = ['sandbox-deferred'] if model == 'demo-deferred' else ['sandbox-a', 'sandbox-b']
        routes[model] = list(zip(names, targets))
    for name, targets in routes.items():
        model = models.get(name)
        if model is None:
            model = admin('models', {'name': name, 'maxOutputTokens': 1024})
        mid = model['id']
        current = {r['providerId']: r['upstreamModel'] for r in model['routes']}
        expected = {providers[p]['id']: target for p, target in targets}
        # A member-facing preset may have extra local fallbacks added by its operator.
        # Preserve them, but never accept a substituted target or a non-local fallback.
        extra = current.keys() - expected.keys()
        if (any(current[pid] != expected[pid] for pid in current.keys() & expected.keys())
                or (extra and (name in FIXTURES or not extra <= local_ids or not expected.keys() <= current.keys()))):
            raise RuntimeError('Cannot seed over a different route for ' + name)
        for priority, (pid, target) in enumerate(expected.items(), 1):
            if pid not in current:
                admin(f'models/{mid}/routes', {'providerId': pid, 'upstreamModel': target,
                      'priority': priority * 10, 'costInputPerMillion': '0.5', 'costOutputPerMillion': '1'})
        if not model.get('pricing'):
            admin(f'models/{mid}/pricing', {'inputPerMillion': '1', 'outputPerMillion': '2'})


def prepare(c):
    session = request('/api/session', {'username': 'admin', 'password': c['ADMIN_INITIAL_PASSWORD']})
    if session.get('localSimulation') is not True:
        raise RuntimeError('Expected an isolated gateway. Rebuild without --skip-build.')
    token = session['token']

    def admin(path, data=None, method=None):
        return request('/api/admin/' + path, data, token, method)

    members = {u['username']: u for u in admin('users?includeFixtures=true')}
    for name, password, filename in [('learner', 'DEMO_MEMBER_PASSWORD', 'member.key'),
                                     ('stream_tester', 'DEMO_TEST_PASSWORD', 'test.key')]:
        member = members.get(name)
        if not member:
            member = admin('users', {'username': name, 'role': 'MEMBER'})
            uid = member['id']
            admin(f'users/{uid}/password', {'password': c[password]}, 'PUT')
            admin(f'wallets/{uid}/grants', {'amount': '10', 'idempotencyKey': 'demo-start-' + name})
        uid = member['id']
        keyfile = RUNTIME / filename
        if not keyfile.exists():
            keyfile.write_text(admin(f'users/{uid}/keys', {'name': 'local-' + name})['key'], encoding='ascii')

    install_catalog(admin)
    (RUNTIME / 'stream-policy.ready').touch()
    if not admin('packs'):
        admin('packs', {'title': '新用户限量体验包', 'stock': 20, 'credit': 5,
                        'delaySeconds': 0, 'durationSeconds': 604800})
    return RUNTIME / 'member.key'


def launch(jar, name, args, env):
    target = RUNTIME / (name + '.jar')
    shutil.copyfile(jar, target)
    with (RUNTIME / (name + '.log')).open('wb') as log:
        return subprocess.Popen(['java', '-Xmx480m', '-jar', str(target), '--server.address=127.0.0.1', *args],
                                env=env, stdout=log, stderr=subprocess.STDOUT)


def ready(proc, path):
    for _ in range(90):
        if proc.poll() is not None:
            break
        try:
            request(path)
            return
        except OSError:
            time.sleep(1)
    raise RuntimeError('Service did not start. Check deploy/runtime/*.log')


def main():
    os.chdir(ROOT)
    if os.name != 'nt':
        os.umask(0o077)
    RUNTIME.mkdir(exist_ok=True)
    if '--stop' in sys.argv:
        (RUNTIME / 'stop.request').touch()
        return
    c = config()
    if '--stop-infra' in sys.argv:
        subprocess.run(COMPOSE + ['stop'], check=True)
        return
    cluster = '--cluster' in sys.argv
    for port in ([28086, 19001, 28088] if cluster else [28086, 19001]):
        with socket.socket() as sock:
            if sock.connect_ex(('127.0.0.1', port)) == 0:
                raise RuntimeError(f'Port {port} is busy. If the demo is running, visit {BASE}/console/')
    if subprocess.run(WSL + ['docker', 'info'], capture_output=True).returncode:
        if not WSL:
            raise RuntimeError('Start Docker with Compose v2 before launching TokenHub.')
        subprocess.run(WSL + ['service', 'docker', 'start'], check=True)
        for _ in range(30):
            if subprocess.run(WSL + ['docker', 'info'], capture_output=True).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError('Start Docker in WSL Ubuntu, then retry.')
    compose = COMPOSE
    if '--capacity-db' in sys.argv:
        compose = [*COMPOSE, '-f', 'deploy/compose.capacity.yml']
    subprocess.run(compose + ['up', '-d', '--wait'], check=True)
    if '--skip-build' not in sys.argv:
        for args in ([], ['-f', 'mock-upstream/pom.xml']):
            wrapper = ['cmd.exe','/c','mvnw.cmd'] if os.name == 'nt' else ['sh','./mvnw']
            subprocess.run([*wrapper, '-B','-ntp', *args,'-DskipTests','package'], check=True)
    env = dict(os.environ, DB_HOST='127.0.0.1', DB_PORT='23317', DB_USER='tokenhub', DB_NAME='tokenhub',
               DB_PASSWORD=c['DEMO_DB_PASSWORD'], REDIS_HOST='127.0.0.1', REDIS_PORT='26382', REDIS_DB='1',
               KAFKA_BOOTSTRAP='127.0.0.1:29094', KAFKA_TOPIC='demo.packs',
               ADMIN_INITIAL_PASSWORD=c['ADMIN_INITIAL_PASSWORD'], PROVIDER_MASTER_KEY=c['PROVIDER_MASTER_KEY'],
               SPRING_CONFIG_IMPORT='optional:file:deploy/runtime/empty.properties')
    # Leave extra time for local Docker / WSL scheduling when several JVMs start together.
    env['SPRING_DATA_REDIS_TIMEOUT']='1s'
    env['TOKENHUB_SETTLEMENT_WAITSECONDS']='12'  # keep the teaching loop short
    if '--capacity-db' in sys.argv:
        env['TOKENHUB_DB_POOL'] = '32'
    env.setdefault('TOKENHUB_PROCUREMENT_DAILYPERPROVIDER', '20')
    env.setdefault('TOKENHUB_PROCUREMENT_PERATTEMPT', '1')
    archived = RUNTIME / 'legacy-test-requests.txt'
    if archived.exists():
        env['TOKENHUB_DEMO_TEST_REQUESTS'] = ','.join(archived.read_text('ascii').split())
    env['SINGLE_GATEWAY'] = 'false' if cluster else 'true'
    if cluster:
        secret = RUNTIME / 'session.key'
        if not secret.exists():
            with secret.open('x', encoding='ascii') as f:
                f.write(base64.b64encode(secrets.token_bytes(32)).decode())
        env['TOKENHUB_SESSION_SECRET'] = secret.read_text('ascii').strip()
    stop = RUNTIME / 'stop.request'
    stop.unlink(missing_ok=True)
    procs = []
    try:
        procs.append(launch('mock-upstream/target/mock-upstream-0.0.1-SNAPSHOT.jar','mock',
                            ['--server.port=19001','--mock.truth-file=deploy/runtime/truth.jsonl'],os.environ))
        ready(procs[0], 'http://127.0.0.1:19001/truth/count')
        isolated = '--tokenhub.demo.local-only=true'
        procs.append(launch('target/tokenhub-0.0.1-SNAPSHOT.jar','gateway',['--server.port=28086', '--tokenhub.node-label=Node-A', isolated],env))
        ready(procs[1], '/actuator/health')
        keyfile = prepare(c)
        if cluster:
            procs.append(launch('target/tokenhub-0.0.1-SNAPSHOT.jar','peer',['--server.port=28088', '--tokenhub.node-label=Node-B', isolated],env))
            ready(procs[2], 'http://127.0.0.1:28088/actuator/health')
            check = request('/api/session', {'username':'stream_tester','password':c['DEMO_TEST_PASSWORD']})['token']
            try:
                verify_peer_session(BASE,'http://127.0.0.1:28088',check)
            finally:
                request('/api/session',token=check,method='DELETE')
            print('Peer: http://127.0.0.1:28088/console/')
        print(BASE + '/console/   admin / learner  |  Local simulation only. No vendor calls.')
        print('Local passwords: deploy/demo.env  |  API key:', keyfile, flush=True)
        # Keep a surviving gateway available when testing a single process failure.
        while not stop.exists() and procs[0].poll() is None and any(p.poll() is None for p in procs[1:]):
            time.sleep(1)
    except KeyboardInterrupt:
        pass
    finally:
        for proc in reversed(procs):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


if __name__ == '__main__':
    main()
