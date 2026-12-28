"""Run against an idle stream_tester on demo.py --cluster --capacity-db.

python -B scripts/stream_resume_test.py --offline   # no credentials or network
python -B scripts/stream_resume_test.py             # local mock routes only
python -B scripts/stream_resume_test.py --require-kafka  # also check both gateways' counters

The integration run writes ordinary demo requests and charges. It never resets
the wallet, mock truth, or history, and never starts a service.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, ExitStack
from threading import Barrier
from decimal import Decimal
from http.client import HTTPConnection
from io import BytesIO
from itertools import islice
import json
from pathlib import Path
import re
import time
from uuid import uuid4


FIRST, PEER, MOCK = 28086, 28088, 19001
ME = '/api/me'
CHAT = ME + '/chat/completions'
STREAMS = ME + '/streams/'
REQUESTS = ME + '/requests/'
DONE = b'[DONE]'
MILLION = Decimal(1_000_000)
MODELS = {'demo-chat': 'mock-small', 'demo-stall': 'mock-stall',
          'demo-nousage': 'mock-nousage', 'demo-cut': 'mock-cut'}


@contextmanager
def http(port, path, token=None, body=None, headers=None, method=None, statuses=(200,), timeout=15):
    """One socket per request. Closing before EOF also drops the TCP reader."""
    conn = HTTPConnection('127.0.0.1', port, timeout=timeout)
    fields = {'Content-Type': 'application/json', **(headers or {})}
    if token:
        fields['Authorization'] = 'Bearer ' + token
    try:
        conn.request(method or ('GET' if body is None else 'POST'), path,
                     None if body is None else json.dumps(body).encode(), fields)
        with conn.getresponse() as response:
            assert response.status in statuses, (port, path, response.status, statuses)
            yield response
    finally:
        conn.close()


def query(port, path, token=None, body=None, **kwargs):
    with http(port, path, token, body, **kwargs) as response:
        data = response.read()
        return json.loads(data) if data else None


def stream_id(response, expected=None):
    assert response.headers.get_content_type() == 'text/event-stream'
    rid = response.headers.get('X-Request-Id', '')
    assert re.fullmatch('[0-9A-Z]{26}', rid) and (expected is None or expected == rid), (expected, rid)
    return rid


def frames(lines, after=0):
    """Check the cursor on every SSE event, preserving raw payloads for replay comparisons."""
    pending = []
    terminal = False
    for raw in lines:
        line = raw.rstrip(b'\r\n')
        if line.startswith(b':'):
            continue
        if line:
            pending.append(line)
            continue
        if not pending:
            continue
        after += 1
        assert not terminal, 'event after terminal frame'
        assert len(pending) == 2 and pending[0].startswith(b'id:') and pending[1].startswith(b'data:'), after
        assert pending[0][3:].strip() == str(after).encode(), ('cursor mismatch', after)
        data = pending[1][5:].lstrip(b' ')
        pending.clear()
        if data == DONE:
            terminal = True
        else:
            obj = json.loads(data.decode('utf-8'))
            assert isinstance(obj, dict) and ('error' in obj or 'choices' in obj), after
            terminal = 'error' in obj
        yield data
    assert not pending, 'EOF inside an SSE event'


def resume(port, token, rid, after=0, ref=None, sdk=False, take=None, timeout=15):
    path = ('/v1/streams/' if sdk else STREAMS) + ('by-ref/' + ref if ref else rid)
    with http(port, path + '?after=' + str(after), token, timeout=timeout) as response:
        stream_id(response, rid)
        events = frames(response, after)
        return list(events if take is None else islice(events, take))


def receipt(token, rid, timeout=10):
    deadline = time.monotonic() + timeout
    while True:
        row = query(PEER, REQUESTS + rid, token)
        if row['state'] in ('FAILED', 'SUCCEEDED'):
            return row
        assert time.monotonic() < deadline, (rid, row['state'], 'still pending')
        time.sleep(.1)


def check_routes(admin):
    """Never exercise a demo model if its route was repointed at a paid provider."""
    providers = {p['id']: p for p in query(FIRST, '/api/admin/providers?includeFixtures=true', admin)}
    models = {m['name']: m for m in query(FIRST, '/api/admin/models?includeFixtures=true', admin)}
    for name, upstream in MODELS.items():
        model = models[name]
        assert model['supportsStreaming'] and len(model['routes']) == 1, name
        route = model['routes'][0]
        provider = providers[route['providerId']]
        assert provider['baseUrl'] in ('http://localhost:19001/v1', 'http://127.0.0.1:19001/v1'), name
        assert route['upstreamModel'] == upstream and provider['inputMeter'] == 'MOCK_UTF8', name
        assert provider['cancellationMode'] == 'DISCONNECT', name
        assert Decimal(model['pricing']['inputPerMillion']) == 1
        assert Decimal(model['pricing']['outputPerMillion']) == 2
        assert Decimal(route['costInputPerMillion']) == Decimal('.5')
        assert Decimal(route['costOutputPerMillion']) == 1
    query(MOCK, '/truth/count')


def check_events(events, rid, words, finish, usage, error):
    assert events, ('missing replay', rid)
    if error:
        assert DONE not in events, rid
        failure = json.loads(events[-1])['error']
        assert failure['code'] == error and failure['request_id'] == rid, rid
    else:
        assert events[-1] == DONE, rid
    chunks = [json.loads(e) for e in events[:-1]]
    assert len({c['id'] for c in chunks}) == 1, rid
    choices = [c['choices'][0] for c in chunks]
    assert choices[0]['delta']['role'] == 'assistant', rid
    assert len(choices) == 1 + words + int(bool(finish)), rid
    text = [c['delta']['content'] for c in choices[1:1 + words]]
    assert all(text) and text[:4] == ['这是', '模拟', '上游', '的'], rid
    assert choices[-1].get('finish_reason') == finish, rid
    assert [c['finish_reason'] for c in choices if c.get('finish_reason')] == ([finish] if finish else []), rid
    reports = [c['usage'] for c in chunks if c.get('usage')]
    if usage:
        assert reports == [dict(prompt_tokens=1, completion_tokens=words, total_tokens=1 + words)], rid
    else:
        assert not reports, rid


def check_bill(row, source, reason, words):
    rid = row['rid']
    assert row.get('reason') == reason and row.get('source') == source, (rid, row.get('reason'), row.get('source'))
    assert row['delivered'] == words and Decimal(row['reserved']) == 0, rid
    if not source:
        assert row['state'] == 'FAILED' and row.get('charged') is None, rid
        return Decimal(0)
    inputs = 0 if reason == 'NO_USAGE_LIMIT' else 1
    # The short Chinese fixtures have one billable output token per non-empty delta.
    assert row['state'] == 'SUCCEEDED' and (row['inputTokens'], row['outputTokens']) == (inputs, words), rid
    charge = Decimal(inputs + 2 * words) / MILLION
    assert Decimal(row['charged']) == charge <= Decimal(row['holdAmount']), rid
    return charge


def check_ledger(entries, charges, before, after):
    assert len(entries) == len(charges) and all(e['entryType'] == 'CHARGE' for e in entries)
    assert {e['idemKey']: -Decimal(e['amount']) for e in entries} == charges
    assert Decimal(after['reserved']) == 0 and Decimal(after['available']) == Decimal(after['balance'])
    assert Decimal(before['balance']) - Decimal(after['balance']) == sum(charges.values())


def kafka_counts():
    path = '/actuator/metrics/tokenhub.stream.replay.hints?tag=result:'

    def count(port, result):
        readings = query(port, path + result)['measurements']
        return int(next(m['value'] for m in readings if m['statistic'] == 'COUNT'))

    return count(FIRST, 'sent'), count(PEER, 'received')


def parallel_readers(member, rid, ref, after):
    """Thirty-two concurrent, read-only subscriptions to one ongoing generation."""
    ready = Barrier(32, timeout=10)

    def follow(i):
        port = FIRST if i % 2 == 0 else PEER
        ready.wait()
        started = time.monotonic()
        frames_read = resume(port, member, rid, after, ref=ref if i % 4 < 2 else None)
        return started, time.monotonic(), frames_read

    with ThreadPoolExecutor(max_workers=32) as pool:
        rows = list(pool.map(follow, range(32)))
    overlap = min(r[1] for r in rows) - max(r[0] for r in rows)
    assert overlap > 0 and rows[0][2] and all(r[2] == rows[0][2] for r in rows), 'concurrent read mismatch'
    print('PASS 32 readers, identical suffix events', len(rows[0][2]), 'overlap ms', round(1000 * overlap, 1))
    return rows[0][2]


def run(member, admin, key, require_kafka=False, readers32=False):
    if not __debug__:
        raise RuntimeError('Assertions required. Remove -O and PYTHONOPTIMIZE.')
    check_routes(admin)
    assert query(PEER, '/api/session', member)['username'] == 'stream_tester'
    hint = key[:10] + '...' + key[-4:]
    key_id, = [k['id'] for k in query(FIRST, ME + '/keys', member) if k['keyHint'] == hint]
    before = query(FIRST, ME + '/wallet', member)
    assert Decimal(before['reserved']) == 0, 'keep stream_tester idle during this test'
    ledger = ME + '/ledger?size=100'
    previous = max((e['id'] for e in query(FIRST, ledger, member)['items']), default=0)
    recent = query(FIRST, ME + '/requests?includeFixtures=true', member)
    if require_kafka:
        starting_sent, starting_received = kafka_counts()
    expected = {}

    def balance():
        return Decimal(before['balance']) - sum(e[3] for e in expected.values())

    def case(name, model, limit, words, source, reason, finish=None, error=None):
        ref = str(uuid4())
        headers = {'X-Stream-Ref': ref, 'Idempotency-Key': ref, 'X-Console-Key-Id': str(key_id)}
        show = name != 'normal'
        body = dict(model=model, stream=True, max_tokens=limit, stream_options={'include_usage': show},
                    messages=[{'role': 'user', 'content': 'test' if name == 'offline' else 'seed'}])
        with http(FIRST, CHAT, member, body, headers) as response:
            rid = stream_id(response)
            if name == 'normal':
                received = list(frames(response))
                assert all('usage' not in json.loads(e) for e in received if e != DONE), rid
            elif name == 'offline':
                # Keep the id only for audit. Reconnect with the client reference and cursor zero.
                received = []
            else:
                count = 5 if name == 'stop' else 3
                received = list(islice(frames(response), count))
                assert len(received) == count and json.loads(received[-1])['choices'][0]['delta']['content'], rid

        if name == 'live':
            # Drop a second connection, then follow from the original node as well as the peer.
            received += resume(PEER, member, rid, len(received), ref=ref, take=4)
            assert len(received) == 7
            active = query(PEER, REQUESTS + rid, member)
            assert active['state'] == 'IN_FLIGHT' and Decimal(active['reserved']) == Decimal(active['holdAmount']) > 0
            assert active.get('charged') is None and Decimal(active['balance']) == balance(), rid
            for path in (STREAMS + rid, STREAMS + 'by-ref/' + ref):
                with http(PEER, path + '?after=0', admin, statuses=(403,)):
                    pass
            with http(FIRST, STREAMS + rid + '?after=-1', member, statuses=(400,)):
                pass
            with http(PEER, '/v1/streams/' + rid + '?after=0', member, statuses=(401,)):
                pass
            parallel = parallel_readers(member, rid, ref, 7) if readers32 else None
            with http(PEER, STREAMS + rid + '?after=7', member) as reader:
                stream_id(reader, rid)
                suffix = resume(FIRST, member, rid, 7)
                assert suffix == list(frames(reader, 7)), rid
                assert parallel is None or parallel == suffix, 'parallel readers differ from complete replay'
                received += suffix
        if name == 'stop':
            with http(PEER, REQUESTS + rid + '/stop', admin, {}, statuses=(403,)):
                pass  # Admin sessions cannot act on member requests.
            stopped = query(PEER, REQUESTS + 'stop-pending', member, {'ref': ref})
            assert stopped['accepted'] and stopped['phase']=='STOPPING' and stopped['rid'] == rid, rid
            assert not query(FIRST, REQUESTS + rid + '/stop', member, {})['accepted'], rid

        # No subscriber is connected while the offline, cut and no-usage cases finish.
        row = receipt(member, rid)
        if name == 'offline':
            with http(PEER, STREAMS + 'by-ref/' + ref, member, method='HEAD') as head:
                stream_id(head, rid)
                assert head.headers.get('X-Answer-Retention-Hours') == '24'
                assert 'no-store' in head.headers.get('Cache-Control', '') and head.read() == b''
        if name not in ('normal', 'live'):
            received += resume(PEER, member, rid, len(received), ref=ref)
        check_events(received, rid, words, finish, show and source == 'REPORTED', error)
        assert resume(FIRST, member, rid) == received, rid
        assert resume(PEER, key, rid, 1, sdk=True) == received[1:], rid
        assert resume(PEER, member, rid, len(received) - 1) == received[-1:], rid
        assert resume(FIRST, member, rid, len(received)) == [], rid
        if name == 'live':
            with http(PEER, STREAMS + rid + '?after=' + str(len(received) + 1), member, statuses=(409,)):
                pass
            assert resume(PEER, key, rid, 7, ref=ref, sdk=True) == received[7:], rid
            with http(PEER, CHAT, member, body, headers, statuses=(409,)) as duplicate:
                assert duplicate.headers.get('X-Request-Id') == rid
            with http(PEER, CHAT, member, body, {**headers, 'Idempotency-Key': str(uuid4())}, statuses=(409,)):
                pass
            assert not query(PEER, REQUESTS + rid + '/stop', member, {})['accepted']
        assert row == receipt(member, rid), ('replay changed receipt', rid)
        charge = check_bill(row, source, reason, words)
        assert row['attemptNo'] == 1 and row['attemptId'] and row['reservedAt'] and row['attemptStarted'], rid
        assert Decimal(row['releasedAmount']) + charge == Decimal(row['holdAmount']), rid
        assert rid not in expected
        expected[rid] = (model, words, source, charge)
        assert balance() == Decimal(row['balance']), rid
        print('PASS', name, rid, len(received), 'events, charged', charge, flush=True)

    case('normal', 'demo-chat', 8, 8, 'REPORTED', 'OUTPUT_LIMIT', finish='length')
    case('live', 'demo-chat', 96, 96, 'REPORTED', 'OUTPUT_LIMIT', finish='length')
    case('offline', 'demo-chat', 32, 24, 'REPORTED', None, finish='stop')
    case('stop', 'demo-stall', 8, 4, 'ESTIMATED', 'CLIENT_STOP', error='client_stop')
    case('no usage', 'demo-nousage', 8, 8, 'ESTIMATED', 'NO_USAGE_LIMIT', finish='length')
    case('upstream cut', 'demo-cut', 8, 4, None, 'UPSTREAM_BROKEN', error='upstream_error')

    history = query(PEER, ME + '/requests?includeFixtures=true', member)
    assert [r['rid'] for r in history] == (list(reversed(expected)) + [r['rid'] for r in recent])[:50], \
        'unexpected request history change, keep stream_tester idle'
    truth = [t for t in query(MOCK, '/truth') if t['requestId'] in expected]
    assert len(truth) == len(expected) == len({t['requestId'] for t in truth}), 'missing or repeated upstream call'
    for call in truth:
        rid = call['requestId']
        model, words, source, _ = expected[rid]
        ending = {'demo-cut': 'cut', 'demo-stall': 'hung_up'}.get(model, 'finished')
        assert call['stream'] and call['ending'] == ending and call['model'] == MODELS[model], rid
        assert call['promptTokens'] == 1 and call['completionTokens'] == words, rid
        attempt, = query(PEER, '/api/admin/requests/' + rid, admin)['attemptList']
        assert attempt['attemptId'] == call['attemptId'] == receipt(member, rid)['attemptId'], rid
        if source == 'REPORTED':
            assert attempt['state'] == 'COMPLETED' and Decimal(attempt['cost']) * MILLION == Decimal('.5') + words
        else:
            assert attempt['state'] == 'UNKNOWN' and attempt.get('cost') is None, rid
    charges = {'charge:' + rid: e[3] for rid, e in expected.items() if e[3]}
    entries = [e for e in query(PEER, ledger, member)['items'] if e['id'] > previous]
    after = query(PEER, ME + '/wallet', member)
    check_ledger(entries, charges, before, after)
    print('PASS', len(truth), 'mock calls,', len(entries), 'charges, total', sum(charges.values()), 'reserved 0')
    if require_kafka:
        deadline = time.monotonic() + 5
        while True:
            sent, consumed = kafka_counts()
            delta = (sent - starting_sent, consumed - starting_received)
            if min(delta) > 0:
                break
            assert time.monotonic() < deadline, ('missing Kafka notifications', delta)
            time.sleep(.2)
        print('PASS Kafka notifications, origin sent', delta[0], 'peer received', delta[1])


def offline():
    from unittest import TestCase
    test = TestCase()
    piece = b'id: 2\r\ndata: {"choices":[]}\r\n\r\n'
    end = b'id: 3\ndata: [DONE]\n\n'
    error = b'id: 3\ndata: {"error":{}}\n\n'
    assert list(frames(BytesIO(b': keepalive\n\n' + piece + end), 1)) == [b'{"choices":[]}', DONE]
    assert list(frames(BytesIO(piece + error), 1))[-1] == b'{"error":{}}'
    for bad in (piece + piece, end, piece[:-2], piece + error + end, b'data: [DONE]\n\n'):
        with test.assertRaises(AssertionError):
            list(frames(BytesIO(bad), 1))

    def chunk(delta, reason=None, **fields):
        return json.dumps(dict(id='mock', choices=[dict(delta=delta, finish_reason=reason)], **fields)).encode()

    prefix = [chunk(dict(role='assistant', content=''))]
    prefix += [chunk(dict(content=w)) for w in ('这是', '模拟', '上游', '的')]
    last = chunk(dict(content=''), 'length', usage=dict(prompt_tokens=1, completion_tokens=4, total_tokens=5))
    stopped = b'{"error":{"request_id":"1","code":"client_stop"}}'
    check_events(prefix + [last, DONE], '1', 4, 'length', True, None)
    check_events(prefix + [stopped], '1', 4, None, False, 'client_stop')
    with test.assertRaises(AssertionError):
        check_events(prefix + [DONE], '1', 4, None, False, 'client_stop')

    bill = dict(rid='1', reason='CLIENT_STOP', source='ESTIMATED', delivered=4, reserved='0',
                state='SUCCEEDED', inputTokens=1, outputTokens=4, charged='.000009', holdAmount='.0001')
    charges = {'charge:1': check_bill(bill, 'ESTIMATED', 'CLIENT_STOP', 4)}
    entries = [dict(idemKey='charge:1', amount='-.000009', entryType='CHARGE')]
    before = dict(balance='1')
    after = dict(balance='.999991', reserved='0', available='.999991')
    check_ledger(entries, charges, before, after)
    for changes in (dict(charged='.000010'), dict(reserved='.000001'), dict(outputTokens=5)):
        with test.assertRaises(AssertionError):
            check_bill({**bill, **changes}, 'ESTIMATED', 'CLIENT_STOP', 4)
    for incorrect in ([], entries * 2, [dict(entries[0], idemKey='charge:2')]):
        with test.assertRaises(AssertionError):
            check_ledger(incorrect, charges, before, after)
    print('PASS offline cursor, framing, truncation, terminal and charge checks')


def main():
    if not __debug__:
        raise RuntimeError('Assertions required. Remove -O and PYTHONOPTIMIZE.')
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--offline', action='store_true', help='exercise the test helpers without connecting')
    mode.add_argument('--require-kafka', action='store_true', help='also require producer and peer counter increases')
    parser.add_argument('--readers32', action='store_true', help='add 32 concurrent readers to the same live order')
    args = parser.parse_args()
    if args.offline and args.readers32:
        parser.error('--readers32 requires the local demo')
    offline()
    if args.offline:
        return
    deploy = Path(__file__).resolve().parents[1] / 'deploy'
    values = dict(line.split('=', 1) for line in (deploy / 'demo.env').read_text('ascii').splitlines() if '=' in line)
    key = (deploy / 'runtime/test.key').read_text('ascii').strip()
    with ExitStack() as stack:
        def login(user, password):
            token = query(FIRST, '/api/session', body={'username': user, 'password': values[password]})['token']
            stack.callback(query, FIRST, '/api/session', token, method='DELETE', statuses=(204,))
            return token

        run(login('stream_tester', 'DEMO_TEST_PASSWORD'), login('admin', 'ADMIN_INITIAL_PASSWORD'),
            key, args.require_kafka, args.readers32)


if __name__ == '__main__':
    main()
