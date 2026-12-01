"""Dependency-free checks; no fake claim of Android or model execution."""
from pathlib import Path
import struct
import tempfile
import unittest
import zipfile

from phase5_realtime import arrivals, simulate, peak_metrics
from phase5_android_audit import audit_aar, elf_identity, ABI_ELF
from phase5_pl_ar import stress_decision, realtime_decision


def execute(items):
    return {'elapsed_ms': 100, 'loads': 3, 'size': len(items),
            'samples': [{'round': i, 'polish': t, 'output': t, 'eos': True, 'ready_ms': 90} for i,t in items]}


def fixture(peak=265, elapsed=300):
    return {'machine':'x86_64', 'platform':'Linux', 'ort':'1.23.2', 'peak_rss_mib':peak,
            'completed':240, 'model_ms_per_sentence':elapsed, 'retained_growth_mib':1,
            'samples':[{'round':i,'polish':str(i),'output':str(i)} for i in range(240)]}


class Phase5Tests(unittest.TestCase):
    def test_arrival_schedule(self):
        self.assertEqual([a[2] for a in arrivals(5,(100,200))],[0,100,300,400,600])

    def test_first_does_not_wait(self):
        r = simulate(arrivals(4,(200,)),6,execute)
        self.assertEqual(r['max_group'],1)
        self.assertEqual(r['p95_queue_ms'],0)
        self.assertEqual(r['p95_delivery_ms'],90)

    def test_group_only_pending(self):
        r = simulate(arrivals(7,(20,)),6,execute)
        self.assertGreater(r['max_group'],1)
        self.assertEqual(r['dropped'],0)
        self.assertEqual([s['id'] for s in r['samples']],list(range(7)))

    def test_overload_accounted(self):
        r = simulate(arrivals(50,(1,)),3,execute,900,queue_limit=6)
        self.assertGreater(r['dropped'],0)
        self.assertEqual(r['completed']+r['dropped'],50)
        self.assertLessEqual(r['max_pending'],6)
        self.assertEqual(r['samples'][-1]['id'],49)

    def test_handoff_cost(self):
        r = simulate(arrivals(2,(2000,)),6,execute,900)
        self.assertEqual(r['p95_delivery_ms'],990)

    def test_invalid_queue(self):
        with self.assertRaises(ValueError):
            simulate(arrivals(2,(100,)),7,execute)

    def test_invalid_completion(self):
        def bad(items):
            r=execute(items); r['samples'][0]['eos']=False; return r
        with self.assertRaises(ValueError):
            simulate(arrivals(2,(100,)),3,bad)

    def test_peak_uses_max_of_all_counters(self):
        r=peak_metrics([{'rss_mib':293.59,'hwm_mib':293.22},{'rss_mib':200,'hwm_mib':293.22}])
        self.assertEqual(r['peak_rss_mib'],293.59)
        self.assertGreater(r['rss_exceeds_hwm_mib'],0)

    def test_speed_gain_does_not_require_memory_saving(self):
        self.assertTrue(stress_decision(fixture(),fixture(peak=264,elapsed=72))['eligible'])

    def test_memory_cap_and_regression(self):
        self.assertFalse(stress_decision(fixture(),fixture(peak=300,elapsed=72))['eligible'])
        self.assertFalse(stress_decision(fixture(),fixture(peak=271,elapsed=72))['eligible'])

    def test_reject_text_change(self):
        b=fixture(peak=250,elapsed=72); b['samples'][0]['output']='wrong'
        self.assertFalse(stress_decision(fixture(),b)['eligible'])

    def test_reject_retained_growth(self):
        b=fixture(peak=250,elapsed=72); b['retained_growth_mib']=20
        self.assertFalse(stress_decision(fixture(),b)['eligible'])

    def test_realtime_checks_coverage_and_delay(self):
        base={**fixture(), 'coverage':1.,'dropped':0,'p95_delivery_ms':300,
              'samples':[{'id':0,'polish':'0','output':'0'}]}
        self.assertTrue(realtime_decision(fixture(),base,base,'dialogue')['eligible'])
        self.assertFalse(realtime_decision(fixture(),base,{**base,'coverage':.9,'dropped':1},'dialogue')['eligible'])
        self.assertFalse(realtime_decision(fixture(),base,{**base,'p95_delivery_ms':700},'dialogue')['eligible'])

    def test_elf_and_abi_inventory(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/'fake.aar'
            with zipfile.ZipFile(path,'w') as archive:
                for abi,(klass,machine) in ABI_ELF.items():
                    head=bytearray(20); head[:4]=b'\x7fELF'; head[4]=klass; head[5]=1
                    struct.pack_into('<H',head,18,machine)
                    self.assertEqual(elf_identity(head),(klass,machine))
                    archive.writestr(f'jni/{abi}/libonnxruntime.so',head)
                    if abi=='arm64-v8a':
                        archive.writestr(f'jni/{abi}/libonnxruntime4j_jni.so',head)
            result=audit_aar(path)
            self.assertFalse(result['armeabi-v7a']['packaged'])
            self.assertTrue(result['arm64-v8a']['packaged'])


if __name__=='__main__':
    unittest.main()