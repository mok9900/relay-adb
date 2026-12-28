import unittest
import io
from types import SimpleNamespace
from relay_snapshot import SnapshotManager, parse_snapshot_list, read_console_response, local_console

def table(names):
    return "List of snapshots present on all disks:\nID TAG VM SIZE DATE VM CLOCK\n" + "".join(
        f"{i} {name} 128M 2026-12-28 12:00:00 00:01:20.000\n" for i, name in enumerate(names, 1)) + "OK"

class Fake:
    def __init__(self, names=None, qemu="1", missing=False):
        self.names=list(names or [])
        self.qemu=qemu
        self.missing=missing
        self.commands=[]
    def __call__(self,args,**kwargs):
        self.commands.append(args)
        if args[0]=="emulator":
            return SimpleNamespace(stdout="Android emulator version 35.3.11",stderr="")
        command=args[3:]
        if command==["get-state"]: result="device"
        elif command==["shell","getprop","ro.kernel.qemu"]: result=self.qemu
        elif command==["shell","getprop","ro.build.version.sdk"]: result="34"
        elif command==["shell","getprop","ro.product.cpu.abilist"]: result="x86_64"
        elif command[:2]==["shell","getprop"]: result="fixture"
        elif command==["emu","avd","snapshot","list"]: result=table(self.names)
        elif command[:4]==["emu","avd","snapshot","save"]:
            if not self.missing:self.names.append(command[4])
            result="OK"
        else: raise AssertionError(command)
        return SimpleNamespace(stdout=result,stderr="")

class SnapshotTests(unittest.TestCase):
    def mgr(self,fake):
        return SnapshotManager("emulator-5554", fake, lambda label:"relay-"+label+"-fixture")
    def test_list(self):
        fake=Fake(["default_boot"])
        result=self.mgr(fake).list()
        self.assertEqual(result["snapshotNames"],["default_boot"])
        self.assertEqual(result["compatibility"]["apiLevel"],34)
        self.assertNotIn("serial",result)
        self.assertFalse(any("save" in call for call in fake.commands))
    def test_save(self):
        fake=Fake(["default_boot"])
        result=self.mgr(fake).save("test",confirmed=True)
        self.assertTrue(result["verifiedInConsoleList"])
        self.assertEqual(fake.names,["default_boot","relay-test-fixture"])
    def test_no_consent_or_unsafe_name(self):
        fake=Fake()
        for label,confirmed in [("test",False),("../test",True),("default_boot",True)]:
            with self.assertRaises(ValueError):self.mgr(fake).save(label,confirmed=confirmed)
        self.assertEqual(fake.commands,[])
    def test_reject_non_emulator(self):
        with self.assertRaises(ValueError):SnapshotManager("physical123",Fake())
        fake=Fake(qemu="0")
        with self.assertRaises(RuntimeError):self.mgr(fake).save("test",confirmed=True)
        self.assertFalse(any("save" in call for call in fake.commands))
    def test_no_overwrite(self):
        fake=Fake(["relay-test-fixture"])
        with self.assertRaises(RuntimeError):self.mgr(fake).save("test",confirmed=True)
        self.assertFalse(any("save" in call for call in fake.commands))
    def test_unverified_after_save(self):
        fake=Fake(missing=True)
        with self.assertRaises(RuntimeError):self.mgr(fake).save("test",confirmed=True)
        self.assertEqual(sum("save" in call for call in fake.commands),1)
    def test_explicit_local_console_uses_same_serial(self):
        fake=Fake();calls=[]
        def fixture(serial,command,timeout):
            calls.append((serial,command));return "No snapshots available.\nOK"
        manager=SnapshotManager("emulator-5554",fake,use_local_console=True,local=fixture)
        self.assertEqual(manager.names(),[])
        self.assertEqual(calls,[("emulator-5554","avd snapshot list")])
        self.assertFalse(any("emu" in cmd for cmd in fake.commands))
    def test_console_read_bounds_and_command_guard(self):
        self.assertEqual(read_console_response(io.BytesIO(b"Android Console: fixture\nOK\n")),"Android Console: fixture\nOK")
        with self.assertRaises(RuntimeError):read_console_response(io.BytesIO(b"partial\n"))
        with self.assertRaises(RuntimeError):read_console_response(io.BytesIO(b"x"*8193+b"\n"))
        with self.assertRaises(ValueError):local_console("emulator-5554","avd snapshot delete test")
        with self.assertRaises(ValueError):local_console("emulator-9999","avd snapshot list")
    def test_parser_fail_closed(self):
        for bad in ("KO: failure","OK","unexpected output\nOK", "ID TAG VM SIZE DATE VM CLOCK\nmalformed\nOK"):
            with self.assertRaises(RuntimeError):parse_snapshot_list(bad)
        self.assertEqual(parse_snapshot_list("No snapshots available.\nOK"),[])
        # Exact empty-list wording observed from running API30 emulator, run 52230958079.
        self.assertEqual(parse_snapshot_list("There is no snapshot available.\nOK"),[])
if __name__=="__main__": unittest.main()
