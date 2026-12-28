"""Isolated live acceptance fixtures. Imported only by dual_live.py."""
import base64
import datetime
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
DOCKER = ['wsl.exe','-d','Ubuntu','-u','root','--exec','docker']
DAILY = '0.05'
PER_REQUEST = '0.0008'


def docker(*args, payload=b'', timeout=60):
    result = subprocess.run([*DOCKER,*args], input=payload, capture_output=True, timeout=timeout, check=True)
    return result.stdout


def unique_id(output):
    value = output.decode('ascii').strip()
    if not re.fullmatch(r'[a-f0-9]{64}', value):
        raise ValueError('Expected a single local MySQL container')
    return value


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1',0))
        return s.getsockname()[1]


def env_bytes(**values):
    return ''.join(f'{key}={value}\n' for key,value in values.items()).encode('ascii')


def start_container(stack, image, port, internal, env, *command, tmpfs=False):
    name = 'thproduction-'+secrets.token_hex(6)
    options = ['--tmpfs','/var/lib/mysql:rw,nosuid,size=512m'] if tmpfs else []
    container = unique_id(docker('run','-d','--pull','never','--name',name,
        '--log-driver','none','-p',f'127.0.0.1:{port}:{internal}',*options,
        '--env-file','/dev/stdin',image,*command,payload=env))
    stack.callback(docker,'rm','-fv',container)
    return container


def wait_mysql(container):
    for _ in range(45):
        try:
            docker('exec','-i',container,'sh','-es',payload=b"""export MYSQL_PWD="$MYSQL_PASSWORD"
exec mysql --no-defaults -h127.0.0.1 -utokenhub tokenhub_prod -e 'SELECT 1'
""",timeout=5)
            return
        except subprocess.CalledProcessError:
            if docker('inspect','--format','{{.State.Running}}',container).strip()!=b'true':
                raise RuntimeError('MySQL stopped')
            time.sleep(.5)
    raise TimeoutError('MySQL startup')


def check(value):
    if not value:
        raise RuntimeError('Unexpected smoke result')


def isolated_services(stack,env,*,mysql_options=None):
    mysql,redis,kafka = (int(env[key]) for key in ('DB_PORT','REDIS_PORT','KAFKA_PORT'))
    db_flags = ('--skip-log-bin',) if mysql_options is None else tuple(mysql_options)
    db=start_container(stack,'mysql:8.0',mysql,3306,
        env_bytes(MYSQL_DATABASE='tokenhub_prod', MYSQL_USER='tokenhub',
                  MYSQL_PASSWORD=env['DB_PASSWORD'],MYSQL_RANDOM_ROOT_PASSWORD='yes'),
        *db_flags,tmpfs=mysql_options is None)
    cache=start_container(stack,'redis:7.2',redis,6379,b'','sleep','900')
    docker('exec','-i','--user','redis',cache,'redis-server','-',
           payload=('daemonize yes\nsave ""\nrequirepass '+env['REDIS_PASSWORD']+'\n').encode())
    start_container(stack,'apache/kafka:3.9.2',kafka,9092,env_bytes(
        KAFKA_NODE_ID=1,KAFKA_PROCESS_ROLES='broker,controller',
        KAFKA_LISTENERS='INTERNAL://:29092,EXTERNAL://:9092,CONTROLLER://:9093',
        KAFKA_ADVERTISED_LISTENERS=f'INTERNAL://localhost:29092,EXTERNAL://127.0.0.1:{kafka}',
        KAFKA_LISTENER_SECURITY_PROTOCOL_MAP='INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT',
        KAFKA_INTER_BROKER_LISTENER_NAME='INTERNAL',KAFKA_CONTROLLER_LISTENER_NAMES='CONTROLLER',
        KAFKA_CONTROLLER_QUORUM_VOTERS='1@localhost:9093',KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1,
        KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1,KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1,
        KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0,KAFKA_LOG_DIRS='/tmp/production-smoke'))
    wait_mysql(db)
    check(b'NOAUTH' in docker('exec',cache,'redis-cli','PING'))
    return db,cache


def utc():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def failure(exc):
    # Avoid including upstream, SQL or credential values in the report.
    return str(exc) if type(exc) is RuntimeError and str(exc).isidentifier() else type(exc).__name__


def local(port, path, body=None, token=None, method=None):
    conn = http.client.HTTPConnection('127.0.0.1',port,timeout=10)
    try:
        headers = {'Content-Type':'application/json'}
        if token:
            headers['Authorization']='Bearer '+token
        conn.request(method or ('GET' if body is None else 'POST'), path,
                     json.dumps(body) if body is not None else None, headers)
        res = conn.getresponse()
        data = res.read(2**20)
        require(200 <= res.status < 300, 'local_http_'+str(res.status))
        return json.loads(data) if data else {}
    finally:
        conn.close()


def environment():
    ports=set()
    while len(ports)<5:
        ports.add(free_port())
    a,b,mysql,redis,kafka=ports
    env = {k:v for k,v in os.environ.items() if k.upper() in
           ('PATH','JAVA_HOME','SYSTEMROOT','HOMEDRIVE','HOMEPATH','USERPROFILE','TEMP','TMP','WINDIR')}
    env.update(SPRING_PROFILES_ACTIVE='production',SPRING_CONFIG_LOCATION='classpath:/application.yaml',
        SPRING_CONFIG_IMPORT='optional:file:empty.properties',TOKENHUB_ALLOWED_PROVIDER_HOSTS='open.bigmodel.cn',
        TOKENHUB_SESSION_SECRET=base64.b64encode(secrets.token_bytes(32)).decode(),
        PROVIDER_MASTER_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
        PROCUREMENT_DAILY_PER_PROVIDER=DAILY,PROCUREMENT_PER_ATTEMPT=PER_REQUEST,
        ADMIN_INITIAL_PASSWORD=secrets.token_hex(24),DB_PASSWORD=secrets.token_hex(24),
        REDIS_PASSWORD=secrets.token_hex(24),DB_PORT=str(mysql),REDIS_PORT=str(redis),KAFKA_PORT=str(kafka))
    return env,a,b


def boot(stack, root, jar, env, port):
    p=subprocess.Popen(['java','-Xmx320m','-jar',str(jar)],cwd=root,
                       env=dict(env,SERVER_PORT=str(port)),stdin=subprocess.DEVNULL,
                       stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    stack.callback(p.wait,15)
    stack.callback(p.terminate)
    for _ in range(110):
        require(p.poll() is None,'gateway_exited')
        try:
            if local(port,'/actuator/health').get('status')=='UP':
                return
        except (OSError,http.client.HTTPException,RuntimeError):
            pass
        time.sleep(.5)
    raise TimeoutError('startup')


def sql(db, statement):
    # Only stdin carries SQL. MySQL runs inside the disposable test container.
    command=b'export MYSQL_PWD="$MYSQL_PASSWORD"\nexec mysql --no-defaults -N -B --raw -h127.0.0.1 -utokenhub tokenhub_prod <<\'SQL\'\n'
    return docker('exec','-i',db,'sh','-es',payload=command+statement.encode()+b'\nSQL\n').decode().splitlines()
