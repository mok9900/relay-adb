import json
import unittest
from pathlib import Path
import datetime as dt

from validate import validate

class ValidationTest(unittest.TestCase):
    raw = (Path(__file__).parent/'examples'/'stable-build-bound.json').read_bytes()
    build = json.loads(raw)["targetBuild"]
    target_time = dt.datetime(2026,12,11,12,tzinfo=dt.timezone.utc)
    def test_example(self):
        self.assertEqual(validate(self.raw,'stable',self.target_time,True,self.build)['sequence'],1)
    def test_duplicate(self):
        with self.assertRaises(ValueError):
            validate(self.raw.replace(b'"schema": 2',b'"schema": 2,"schema": 2'))
    def test_unsigned_security_field_schema(self):
        obj=json.loads(self.raw)
        obj['settings']['allowPublicRemote']=True
        with self.assertRaises(ValueError):
            validate(json.dumps(obj).encode())
    def test_channel(self):
        with self.assertRaises(ValueError):
            validate(self.raw,'emergency')
    def test_expiry(self):
        with self.assertRaises(ValueError):
            validate(self.raw,now=self.target_time+dt.timedelta(days=90),publish=True)
    def test_higher_ambiguity(self):
        with self.assertRaises(ValueError):
            validate(self.raw.replace(b'"sequence": 1',b'"sequence": 1.0'))
    def test_publish_fails_closed_without_exact_build(self):
        for candidate in (None,{**self.build,"buildId":"relay-foreign"}, {**self.build,"apkSha256":"4"*64}):
            with self.assertRaises(ValueError):
                validate(self.raw,'stable',self.target_time,True,candidate)
    def test_manifest_requires_v2_and_rejects_self_supersession(self):
        for updates in ({'schema':1}, {'supersedes':['example-not-for-publication']},
                        {'generation':0}, {'revision':0}, {'fixes':['duplicate','duplicate']}):
            with self.assertRaises(ValueError):
                validate(json.dumps(json.loads(self.raw) | updates).encode())
