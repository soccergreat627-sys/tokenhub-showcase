"""Import Bailian audit rows for pending Qwen stops using the TokenHub admin API.

  python -B scripts/bailian_audit.py --provider-id 4 --file audit.json --dry-run
  python -B scripts/bailian_audit.py --provider-id 4 --cli --watch-seconds 110

Set TOKENHUB_ADMIN_TOKEN to a short-lived console admin session, never a model key.
--cli uses an already signed-in "bl auth login --console" workspace. This script
does not enable logging, call models or send raw logs, credentials or prompts.
--file accepts one audit row, a JSON array, or a standard data/logs envelope.
Only the required usage fields are forwarded. Purchase amounts require a separate
trusted invoice. With --watch-seconds we retry unavailable audit logs until the
deadline. Only the server decides whether a request is still eligible.

https://help.aliyun.com/zh/model-studio/cli/monitor-log-alert
https://help.aliyun.com/zh/model-studio/model-log
"""
import argparse
import concurrent.futures
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request


UUID = re.compile(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', re.I)
PATH = '/api/admin/reconciliation/bailian-'


def unique_keys(pairs):
    data = dict(pairs)
    if len(data) != len(pairs):
        raise ValueError('ambiguous JSON')
    return data


def decode(value):
    return json.loads(value, object_pairs_hook=unique_keys)


def rows(obj):
    if isinstance(obj, list):
        for item in obj:
            yield from rows(item)
    elif isinstance(obj, dict):
        if 'usage' in obj:
            yield obj
        else:
            wrappers = [obj[k] for k in ('data', 'result', 'logs', 'auditLog', 'log', 'items', 'records') if k in obj]
            if len(wrappers) != 1:
                raise ValueError('unknown log envelope')
            yield from rows(wrappers[0])
    else:
        raise ValueError('expected audit object')


def field(obj, snake, camel):
    if not isinstance(obj, dict) or (snake in obj and camel in obj):
        raise ValueError('ambiguous field')
    return obj.get(snake, obj.get(camel))


def count(value):
    if type(value) is not int or value < 0 or value > 2147483647:
        raise ValueError('invalid counter')
    return value


def audit(row, provider):
    request = field(row, 'request_id', 'requestId')
    if not isinstance(request, str) or not UUID.fullmatch(request):
        raise ValueError('invalid request ID')
    model = row.get('model')
    status = field(row, 'status_code', 'statusCode')
    # The service can export status as a string. Never coerce token counts.
    if status in ('200', '0'):
        status = int(status)
    if not isinstance(model, str) or not model.startswith('qwen') or count(status) not in (0, 200):
        raise ValueError('unexpected model or status')
    raw = row['usage']
    usage = {k: count(field(raw, k, alias)) for k, alias in (
        ('input_tokens', 'inputTokens'), ('output_tokens', 'outputTokens'), ('total_tokens', 'totalTokens'))}
    prompt, output = usage['input_tokens'], usage['output_tokens']
    if not prompt or not output or prompt + output != usage['total_tokens']:
        raise ValueError('inconsistent usage')
    details = field(raw, 'prompt_tokens_details', 'promptTokensDetails')
    if details is not None:
        cached = field(details, 'cached_tokens', 'cachedTokens')
        if cached is not None:
            if count(cached) > prompt:
                raise ValueError('invalid cache usage')
            usage['prompt_tokens_details'] = {'cached_tokens': cached}
    return {'providerId': provider, 'model': model, 'request_id': request, 'status_code': status, 'usage': usage}


def batch(data, provider):
    result = [audit(row, provider) for row in rows(data)]
    if not result or len({entry['request_id'] for entry in result}) != len(result):
        raise ValueError('empty file or duplicate request ID')
    return result


def query(item, provider):
    rid = item['requestId']
    if not isinstance(rid, str) or not UUID.fullmatch(rid):
        raise ValueError('bad pending ID')
    try:
        response = subprocess.run(['bl', 'log', 'audit', 'get', '--request-id', rid, '--output', 'json'],
                                  stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                  timeout=8, check=False)
    except subprocess.TimeoutExpired:
        return None
    if response.returncode:
        return None
    payload = decode(response.stdout)
    if not payload or (isinstance(payload, dict) and 'data' in payload and not payload['data']):
        return None
    entries = batch(payload, provider)
    if len(entries) != 1 or entries[0]['request_id'] != rid or entries[0]['model'] != item['model']:
        raise ValueError('not this audit')
    return entries[0]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def run(args):
    # Never pass the gateway's admin session to the independent supplier CLI.
    token = os.environ.pop('TOKENHUB_ADMIN_TOKEN', '')
    if args.provider_id <= 0 or not 0 <= args.watch_seconds <= 3600:
        raise ValueError('invalid provider ID or poll window')
    if not re.fullmatch(r'https?://(?:127\.0\.0\.1|localhost|\[::1\])(?::[0-9]+)?', args.base_url):
        raise ValueError('loopback URL required')
    if not token and not (args.file and args.dry_run):
        raise ValueError('admin session required')
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def api(path, item=None):
        req = urllib.request.Request(args.base_url + PATH + path,
                                     data=json.dumps(item).encode() if item else None,
                                     headers={'Authorization': 'Bearer ' + token,
                                              'Content-Type': 'application/json'})
        with client.open(req, timeout=5) as response:
            return decode(response.read())

    totals = dict(accepted=0, replayed=0, validated=0, missing=0, rejected=0)
    missing = set()
    deadline = time.monotonic() + args.watch_seconds

    def send(item):
        totals['validated'] += 1
        if not args.dry_run:
            try:
                result = api('audit', item)
            except urllib.error.HTTPError as exc:
                if exc.code not in (400, 409):
                    raise
                totals['rejected'] += 1
                return
            if result.get('accepted') is not True:
                raise ValueError('unexpected response')
            totals['replayed' if result.get('replayed') else 'accepted'] += 1

    if args.file:
        with open(args.file, 'rb') as f:
            for item in batch(decode(f.read()), args.provider_id):
                send(item)
    else:
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            while True:
                pending = api('pending?providerId=' + str(args.provider_id))
                jobs = {pool.submit(query, item, args.provider_id): item['requestId'] for item in pending}
                for job in concurrent.futures.as_completed(jobs):
                    rid = jobs[job]
                    try:
                        entry = job.result()
                    except (ValueError, KeyError, TypeError):
                        totals['rejected'] += 1
                        continue
                    if entry is None:
                        missing.add(rid)
                    else:
                        missing.discard(rid)
                        send(entry)
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                time.sleep(min(5, remaining))

    totals['missing'] = len(missing)
    print(json.dumps(totals))
    return 1 if totals['missing'] or totals['rejected'] else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--provider-id', required=True, type=int)
    parser.add_argument('--base-url', default='http://127.0.0.1:8080')
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--file')
    source.add_argument('--cli', action='store_true')
    parser.add_argument('--dry-run', action='store_true')
    parser.add_argument('--watch-seconds', default=0, type=int)
    args = parser.parse_args()
    if args.file and args.watch_seconds:
        parser.error('watch mode is only available with --cli')
    try:
        return run(args)
    except (OSError, ValueError, TypeError, KeyError, RecursionError):
        print('Check admin session, loopback URL, provider ID, audit format and CLI console login.', file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
