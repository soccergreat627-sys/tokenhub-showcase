"""32 independent generations on the local demo cluster. No provider credentials.

Run with an idle stream_tester. Creates and disables two temporary API keys,
consumes mock credits, and leaves the ordinary ledger and request history intact.
"""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from decimal import Decimal
from itertools import islice
from pathlib import Path
from threading import Barrier
from time import monotonic
from uuid import uuid4

from stream_resume_test import (
    FIRST, PEER, MOCK, ME, CHAT, check_routes, check_ledger, check_bill, check_events,
    http, query, receipt, stream_id, frames, resume,
)


def run():
    config = Path(__file__).resolve().parents[1] / 'deploy' / 'demo.env'
    values = dict(line.split('=', 1) for line in config.read_text('ascii').splitlines() if '=' in line)
    with ExitStack() as stack:
        def login(user, password):
            token = query(FIRST, '/api/session', body={'username': user, 'password': values[password]})['token']
            stack.callback(query, FIRST, '/api/session', token, method='DELETE', statuses=(204,))
            return token

        member = login('stream_tester', 'DEMO_TEST_PASSWORD')
        admin = login('admin', 'ADMIN_INITIAL_PASSWORD')
        check_routes(admin)
        assert query(PEER, '/api/session', member)['username'] == 'stream_tester'
        before = query(FIRST, ME + '/wallet', member)
        assert Decimal(before['reserved']) == 0
        ledger = ME + '/ledger?size=100'
        previous = max((e['id'] for e in query(FIRST, ledger, member)['items']), default=0)
        keys = []
        for _ in range(2):
            own = query(FIRST, ME + '/keys', member, dict(name='load-' + uuid4().hex[:12],
                        requireIdempotency=True), statuses=(201,))
            stack.callback(query, FIRST, ME + '/keys/' + str(own['id']), member, method='DELETE', statuses=(204,))
            keys.append(str(own['id']))

        gate = Barrier(32, timeout=15)

        def generate(i):
            origin, peer = (FIRST, PEER) if i % 2 else (PEER, FIRST)
            ref = str(uuid4())
            headers = {'X-Stream-Ref': ref, 'Idempotency-Key': ref, 'X-Console-Key-Id': keys[i // 16]}
            body = dict(model='demo-chat', stream=True, max_tokens=96, stream_options={'include_usage': True},
                        messages=[{'role': 'user', 'content': 'seed'}])
            gate.wait()
            start = monotonic()
            with http(origin, CHAT, member, body, headers) as response:
                rid = stream_id(response)
                prefix = list(islice(frames(response), 3))
                first = monotonic()
                assert len(prefix) == 3 and response.headers.get('X-Gateway-Node')
            events = prefix + resume(peer, member, rid, after=len(prefix))
            end = monotonic()
            check_events(events, rid, 96, 'length', True, None)
            return rid, start, first, end

        with ThreadPoolExecutor(max_workers=32) as pool:
            rows = list(pool.map(generate, range(32)))
        ids = {row[0] for row in rows}
        assert len(ids) == 32
        overlap = min(r[3] for r in rows) - max(r[1] for r in rows)
        assert overlap > 0
        truth = [t for t in query(MOCK, '/truth') if t['requestId'] in ids]
        assert len(truth) == 32 and {t['requestId'] for t in truth} == ids
        charges = {}
        for upstream in truth:
            rid = upstream['requestId']
            row = receipt(member, rid)
            assert row['attemptId'] == upstream['attemptId'] and row['attemptNo'] == 1
            charge = check_bill(row, 'REPORTED', 'OUTPUT_LIMIT', 96)
            assert Decimal(row['releasedAmount']) + charge == Decimal(row['holdAmount'])
            charges['charge:' + rid] = charge
        entries = [e for e in query(PEER, ledger, member)['items'] if e['id'] > previous]
        check_ledger(entries, charges, before, query(PEER, ME + '/wallet', member))
        assert query(FIRST, '/api/admin/reconciliation', admin)['ok']

        def p95(column):
            # Nearest rank, ceil(.95 * 32) = 31.
            return round(1000 * sorted(r[column] - r[1] for r in rows)[30], 1)

        print('PASS 32 distinct generations, 32 cross-node resumes, 32 attempts, 32 debits, reserved 0')
        print('Client P95 ms to 3 events', p95(2), 'to completion', p95(3),
              'overlap ms', round(overlap * 1000, 1), 'total debit', sum(charges.values()))


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Assertions required')
    run()
