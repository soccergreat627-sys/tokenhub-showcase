"""Run offline checks and the Spring tests on disposable MySQL and Redis.
Requires Python 3.10+, JDK 21+ and local Docker with mysql:8.0 and redis:7.2.
Does not use provider credentials, the demo database, or any existing Redis database.
"""
from contextlib import ExitStack
from pathlib import Path
import os
import secrets
import shutil
import subprocess
import sys
import time
import live_support as fixtures

ROOT = Path(__file__).resolve().parents[1]

def main():
    os.chdir(ROOT)
    subprocess.run([sys.executable, '-B', '-m', 'unittest', 'discover', '-s', 'scripts', '-p', '*test*.py'], check=True)
    subprocess.run([sys.executable, '-B', 'scripts/stream_resume_test.py', '--offline'], check=True)
    if '--offline' in sys.argv:
        return
    if os.name != 'nt' or shutil.which('docker'):
        fixtures.DOCKER = ['docker']
    ports = set()
    while len(ports)<3:
        ports.add(fixtures.free_port())
    db,cache,broker = ports
    pwd=secrets.token_hex(24)
    with ExitStack() as stack:
        cid=fixtures.start_container(stack,'mysql:8.0',db,3306,
            fixtures.env_bytes(MYSQL_DATABASE='tokenhub_test',MYSQL_USER='tokenhub',
            MYSQL_PASSWORD=pwd,MYSQL_RANDOM_ROOT_PASSWORD='yes'),'--skip-log-bin',tmpfs=True)
        fixtures.start_container(stack,'redis:7.2',cache,6379,b'')
        for _ in range(90):
            try:
                fixtures.docker('exec','-i',cid,'sh','-es',
                    payload=b'export MYSQL_PWD="$MYSQL_PASSWORD"\nexec mysql --no-defaults -h127.0.0.1 -utokenhub tokenhub_test -e "SELECT 1"\n',
                    timeout=6)
                break
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                time.sleep(1)
        else:
            raise RuntimeError('Test MySQL did not become ready')
        env={k:v for k,v in os.environ.items() if k.upper() in
             ('PATH','JAVA_HOME','HOME','HOMEDRIVE','HOMEPATH','USERPROFILE','SYSTEMROOT','TEMP','TMP','WINDIR','LANG','COMSPEC','PATHEXT','MAVEN_USER_HOME','LOCALAPPDATA','APPDATA')}
        env.update(DB_HOST='127.0.0.1', DB_PORT=str(db), DB_USER='tokenhub', DB_PASSWORD=pwd,
                   REDIS_HOST='127.0.0.1', REDIS_PORT=str(cache), KAFKA_BOOTSTRAP='127.0.0.1:'+str(broker),
                   KAFKA_TOPIC='test.'+secrets.token_hex(6), SPRING_CONFIG_IMPORT='optional:file:target/test-isolated.properties')
        wrapper=['cmd.exe','/c','mvnw.cmd'] if os.name=='nt' else ['sh','./mvnw']
        subprocess.run([*wrapper,'-B','-ntp','test'],env=env,check=True)
if __name__=='__main__':
    main()
