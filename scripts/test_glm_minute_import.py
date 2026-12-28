import unittest
from copy import deepcopy
from pathlib import Path
from unittest.mock import patch
import glm_minute_import as cli

BILL = Path(__file__).resolve().parents[1] / 'docs/bench/settlement-v15/bill.json'


class TestImport(unittest.TestCase):
    def setUp(self):
        self.bill = cli.decode(BILL.read_bytes())

    def test_historical_aggregate(self):
        rows = cli.normalize(self.bill, 1, 'D')
        self.assertEqual(1, len(rows))
        line = next(iter(rows.values()))
        self.assertEqual((90, 2, '0.000009'), (line['totalTokens'], line['calls'], line['amount']))
        self.assertNotIn('request_id', line)

    def test_invalid_scope_or_counts_fail_closed(self):
        for key, value in [('minute','2026-12-28T18:51'),('matched_key',False),('settled','true'),
                           ('paid','1e-7'),('due','1'),('tokens',1.2),('calls',True),('model','qwen-flash')]:
            bill = deepcopy(self.bill)
            bill['minutes']['D'][key] = value
            with self.subTest(key=key):
                with self.assertRaises(ValueError):
                    cli.normalize(bill, 1)

    def test_duplicate_minute_rejected(self):
        self.bill['minutes']['X'] = self.bill['minutes']['A']
        with self.assertRaises(ValueError):
            cli.normalize(self.bill, 1)

    def test_post_only_once(self):
        args = type('Args', (), dict(provider_id=3, file=BILL, window='D', dry_run=False, watch_seconds=1,
                                    base_url='http://127.0.0.1:8080'))
        with patch.dict(cli.os.environ, TOKENHUB_ADMIN_TOKEN='test'), patch.object(cli.time,'sleep'), \
                patch.object(cli.time,'monotonic',side_effect=[0,0,2]), \
                patch.object(cli.urllib.request,'build_opener') as factory, patch('builtins.print'):
            send = factory.return_value.open
            send.return_value.__enter__.return_value.read.return_value = (
                b'{"mode":"SIMULATION","knownTokens":0,"unknownTokens":90,"residual":58,"unallocated":12,"replayed":false}')
            self.assertEqual(0, cli.run(args))
            send.assert_called_once()
            self.assertEqual(90,cli.decode(send.call_args.args[0].data)['totalTokens'])
