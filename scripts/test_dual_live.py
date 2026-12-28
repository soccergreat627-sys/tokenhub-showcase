"""Offline counterexamples for the real-provider acceptance checks."""
import unittest

import dual_live as live


class DualAcceptance(unittest.TestCase):
    def test_concurrency(self):
        self.assertEqual(live.peak([(1,2),(2,3),(2,4),(3,3)]),2)
        self.assertEqual(live.peak([]),0)

    def test_p95(self):
        rows=[dict(ok=True,ttft=ms,latency=2*ms) for ms in range(1,33)]
        rows.append(dict(ok=False,error='timeout',ttft=4500))
        report=live.summary(rows)
        self.assertEqual(report['ttft_ms'],dict(p50=16,p95=31,max=32))
        self.assertEqual(report['success'],32)
        self.assertEqual(report['errors'],{'timeout':1})

    def test_queue_and_supplier_peaks_are_different(self):
        rows=[dict(ok=True,t0=1,t1=10) for _ in range(4)]
        matched=[dict(node=node,start=begin,end=begin+2,http=200) for node in ['a','b'] for begin in [2,4]]
        report=live.summary(rows,matched)
        self.assertEqual(report['client_peak'],4)
        self.assertEqual(report['attempt_peak'],2)
        self.assertEqual(report['node_peaks'],[1,1])

    def test_retail_and_cost(self):
        x=dict(model=live.SPARK,uid=1,usage=[10,2])
        t=dict(uid=1,status='SUCCEEDED',model=live.SPARK,reason=None,src='REPORTED',attempt='COMPLETED',http=200,p=10,c=2,
               buy='0.000027',paid='0.000036',hold='0.00004')
        live.check_charge(x,t)
        for change in [dict(uid=2),dict(c=3),dict(buy=None),dict(paid='0.000035'),dict(hold='0.000035')]:
            with self.assertRaises(RuntimeError):
                live.check_charge(x,dict(t,**change))

    def test_stopped_no_receipt(self):
        x=dict(model=live.GLM,uid=2,accepted=True,cap=24,pending=True)
        t=dict(uid=2,status='SUCCEEDED',model=live.GLM,reason='CLIENT_STOP',src='ESTIMATED',
               attempt='UNKNOWN',aerr='CLIENT_STOP',stop=1,due=120001,settled=120002,proof=None,rule='STOP_BPE',fallback_i=10,fallback_o=1,
               bpi=10,bpo=1,buy=None,paid='0.0000017',hold='0.0001')
        live.check_charge(x,t)
        for change in [dict(settled=99999),dict(due=120003),dict(bpo=2),dict(rule='STOP_TEXT'),dict(proof='RECEIPT')]:
            with self.assertRaises(RuntimeError):
                live.check_charge(x,dict(t,**change))
        with self.assertRaises(RuntimeError):
            live.check_charge(dict(x,pending=False),t)
