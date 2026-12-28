"""Read trusted settled FlashX minutes and submit them to the local gateway.

  py -3.12 -B scripts/glm_minute_import.py --provider-id 4 --file minutes.json --dry-run
  py -3.12 -B scripts/glm_minute_import.py --provider-id 4 --file minutes.json --window D --watch-seconds 100

The supplier console export must be normalized to the documented V15 minute
format. The operator verifies key scope and the final paid amount. Never put a
model credential in this file. --watch-seconds rereads an atomically updated file.
"""
import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime
from decimal import Decimal
from pathlib import Path

from bailian_audit import NoRedirect, decode

MODEL = 'glm-4-flashx-250414'
API = '/api/admin/reconciliation/glm-minute'


def normalize(data, provider, window=None):
    if type(provider) is not int or provider < 1 or not isinstance(data, dict) or data.get('model') != MODEL:
        raise ValueError('scope')
    minutes = data.get('minutes')
    if not isinstance(minutes, dict) or not minutes or (window and window not in minutes):
        raise ValueError('minutes')
    result = {}
    for name, row in minutes.items():
        if window and window != name:
            continue
        if not isinstance(row, dict) or row.get('model') != MODEL or row.get('matched_key') is not True:
            raise ValueError('key')
        if row.get('settled') is not True:
            raise ValueError('not settled')
        stamp = datetime.fromisoformat(row['minute'])
        if stamp.tzinfo is None or stamp.second or stamp.microsecond:
            raise ValueError('ambiguous time')
        epoch = int(stamp.timestamp())
        if epoch < 1 or epoch % 60 or epoch in result:
            raise ValueError('ambiguous minute')
        for field in ['paid', 'due']:
            if not isinstance(row[field], str) or not re.fullmatch(r'[0-9]{1,12}(?:[.][0-9]{1,12})?', row[field]):
                raise ValueError('amount')
        if Decimal(row['due']) != 0 or Decimal(row['paid']) <= 0:
            raise ValueError('amount')
        if type(row['calls']) is not int or not 1 <= row['calls'] <= 10000:
            raise ValueError('calls')
        if type(row['tokens']) is not int or not 1 <= row['tokens'] <= 2147483647:
            raise ValueError('usage')
        result[epoch] = dict(providerId=provider, model=MODEL, minuteEpoch=epoch,
                             calls=row['calls'], totalTokens=row['tokens'], amount=row['paid'],
                             settled=True, dedicatedKey=True)
    return result


def run(args):
    if not 0 <= args.watch_seconds <= 3600 or not re.fullmatch(
            r'https?://(?:127[.]0[.]0[.]1|localhost|\[::1\])(?::[0-9]+)?', args.base_url):
        raise ValueError('local URL or watch interval')
    token = os.environ.get('TOKENHUB_ADMIN_TOKEN', '')
    if not token and not args.dry_run:
        raise ValueError('admin session')
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    seen = {}
    deadline = time.monotonic() + args.watch_seconds
    while True:
        if args.file.exists():
            rows = normalize(decode(args.file.read_bytes()), args.provider_id, args.window)
            for ts, item in rows.items():
                if ts in seen:
                    if seen[ts] != item:
                        raise ValueError('changed bill')
                    continue
                if args.dry_run:
                    result = dict(minuteEpoch=ts, validated=True, calls=item['calls'], totalTokens=item['totalTokens'])
                else:
                    req = urllib.request.Request(args.base_url + API, data=json.dumps(item).encode(),
                            headers={'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json'})
                    with client.open(req, timeout=15) as response:
                        body = decode(response.read())
                    if body['mode'] not in ('EXACT_TOTAL','LATE_TOTAL','SIMULATION'):
                        raise ValueError('unexpected result')
                    result = {k: body[k] for k in ('mode','knownTokens','unknownTokens','residual','unallocated','replayed')}
                    result['minuteEpoch'] = ts
                seen[ts] = item
                print(json.dumps(result), flush=True)
        left = deadline - time.monotonic()
        if left <= 0:
            break
        time.sleep(min(3, left))
    return 0 if seen else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--file', type=Path, required=True)
    parser.add_argument('--window')
    parser.add_argument('--provider-id', type=int, required=True)
    parser.add_argument('--base-url', default='http://127.0.0.1:8080')
    parser.add_argument('--watch-seconds', type=int, default=0)
    parser.add_argument('--dry-run', action='store_true')
    try:
        return run(parser.parse_args())
    except urllib.error.HTTPError as exc:
        print('Gateway rejected bill (HTTP %s). Check provider, time, attempts and price.' % exc.code, file=sys.stderr)
        return 1
    except (OSError, ValueError, TypeError, KeyError, OverflowError, RecursionError):
        print('Check the local admin session, dedicated key, minute, count and settled amount.', file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
