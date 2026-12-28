"""Offline adapter checks. Run python -B scripts/bailian_audit_test.py."""
import io
import json
import os
import unittest
import uuid
from argparse import Namespace
from contextlib import redirect_stdout
from unittest.mock import patch

import bailian_audit as adapter


class AuditAdapterTest(unittest.TestCase):
    def setUp(self):
        self.rid = str(uuid.uuid4())
        self.row = {
            'model': 'qwen-flash', 'request_id': self.rid, 'status_code': 200,
            'usage': {'input_tokens': 31, 'output_tokens': 16, 'total_tokens': 47,
                      'prompt_tokens_details': {'cached_tokens': 0}},
            'amount': '1', 'workspace_id': 'sensitive', 'extras': {'custom_data': 'disallowed'},
        }

    def test_reject_ambiguous_incomplete_and_fractional_counts(self):
        with self.assertRaises(ValueError):
            adapter.decode('{"model":"a","model":"b"}')
        with self.assertRaises(ValueError):
            adapter.batch([self.row, self.row], 1)
        for changes in ({'total_tokens': 32}, {'input_tokens': 31.5}, {'output_tokens': True},
                        {'prompt_tokens_details': {'cached_tokens': 32}}):
            with self.assertRaises(ValueError):
                adapter.audit(dict(self.row, usage={**self.row['usage'], **changes}), 1)

    def test_null_cache_stays_unknown(self):
        obj = {'data': {'requestId': self.rid, 'statusCode': '0', 'model': 'qwen-flash',
                        'usage': {'inputTokens': 31, 'outputTokens': 8, 'totalTokens': 39}}}
        item, = adapter.batch(obj, 42)
        self.assertEqual(item['status_code'], 0)
        self.assertNotIn('prompt_tokens_details', item['usage'])

    @patch.dict(os.environ, {'TOKENHUB_ADMIN_TOKEN': 'test-session'})
    @patch('urllib.request.build_opener')
    @patch('subprocess.run')
    def test_pending_cli_submit_round_trip(self, cli, client):
        pending = [{'requestId': self.rid, 'model': self.row['model']}]
        client.return_value.open.side_effect = [
            io.BytesIO(json.dumps(pending).encode()), io.BytesIO(b'{"accepted":true,"replayed":false}')]
        cli.return_value.returncode = 0
        cli.return_value.stdout = json.dumps({'data': self.row}).encode()
        args = Namespace(base_url='http://127.0.0.1:8080', provider_id=7, watch_seconds=0, file=None, dry_run=False)
        with redirect_stdout(io.StringIO()) as buf:
            self.assertEqual(adapter.run(args), 0)
        self.assertNotIn(self.rid, buf.getvalue())
        self.assertEqual(json.loads(buf.getvalue())['accepted'], 1)
        self.assertEqual(cli.call_args.args[0], ['bl', 'log', 'audit', 'get', '--request-id', self.rid, '--output', 'json'])
        self.assertNotIn('TOKENHUB_ADMIN_TOKEN', os.environ)
        req = client.return_value.open.call_args.args[0]
        self.assertTrue(req.full_url.endswith('/bailian-audit'))
        self.assertEqual(req.get_header('Authorization'), 'Bearer test-session')
        payload = json.loads(req.data)
        self.assertEqual(set(payload), {'model', 'request_id', 'status_code', 'usage', 'providerId'})
        self.assertEqual(payload['usage'], self.row['usage'])
        self.assertEqual(payload['providerId'], 7)

    @patch('subprocess.run')
    def test_missing_or_mismatched_audit(self, cli):
        pending = {'requestId': self.rid, 'model': 'qwen-flash'}
        cli.return_value.returncode = 1
        self.assertIsNone(adapter.query(pending, 7))
        cli.return_value.returncode = 0
        cli.return_value.stdout = json.dumps({'data': dict(self.row, request_id=str(uuid.uuid4()))}).encode()
        with self.assertRaises(ValueError):
            adapter.query(pending, 7)


if __name__ == '__main__':
    unittest.main()
