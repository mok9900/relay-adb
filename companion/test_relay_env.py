import unittest
from types import SimpleNamespace
from relay_env import scan

class ScannerTest(unittest.TestCase):
    def test_read_only(self):
        calls=[]
        def run(args, **kwargs):
            calls.append(args)
            self.assertEqual(args[:3], ["adb","-s","emulator-5554"])
            values={"get-state":"device","ro.build.version.sdk":"34","ro.product.cpu.abilist":"x86_64,x86"}
            return SimpleNamespace(stdout=values.get(args[-1],"fixture"))
        result=scan("emulator-5554",run)
        self.assertEqual(result["apiLevel"],34)
        self.assertEqual(result["abis"],["x86_64","x86"])
        self.assertNotIn("serial",result)
        self.assertEqual(len(calls),10)
    def test_invalid_serial(self):
        with self.assertRaises(ValueError): scan("device;invalid")
if __name__=="__main__": unittest.main()
