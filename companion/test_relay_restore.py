import hashlib
import json
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from relay_restore import PackageError, AdbTarget, RestoreError, apply, build_file_plan, plan
from test_relay_package import encrypted, payload, PASSWORD

class FakeAdb:
    def __init__(self):
        self.commands=[];self.user=0;self.free=10240
        self.dirs={"/storage/emulated/0/Download"}
        self.files={};self.bad_hash=False
    def __call__(self,args,**kwargs):
        self.commands.append(args)
        cmd=args[3:]
        if cmd==["get-state"]:return SimpleNamespace(stdout=b"device\n")
        assert cmd[:2]==["shell","-T"],cmd
        script=cmd[2]; tokens=shlex.split(script)
        if script=="am get-current-user":out=str(self.user)
        elif script.startswith("test -d "):
            path=tokens[2]
            if path not in self.dirs:raise subprocess.CalledProcessError(1,args)
            out=path
        elif script.startswith("df -k "):
            out=f"Filesystem 1K-blocks Used Available Use% Mounted on\n/data 20000 100 {self.free} 2% /data"
        elif script.startswith("test ! -e "):
            path=tokens[3]
            if path in self.dirs or path in self.files:raise subprocess.CalledProcessError(1,args)
            out="ABSENT"
        elif script.startswith("mkdir "):
            path=tokens[1]
            if path in self.dirs or path in self.files:raise subprocess.CalledProcessError(1,args)
            self.dirs.add(path);out=""
        elif script.startswith("set -C;"):
            path=tokens[-1]
            assert "cat" in tokens
            if path in self.files or path in self.dirs:raise subprocess.CalledProcessError(1,args)
            self.files[path]=kwargs["stdin"].read();out=""
        elif "stat -c %s" in script:
            out=str(len(self.files[tokens[-1]]))
        elif "sha256sum" in script:
            path=tokens[-1]
            out=("0"*64 if self.bad_hash else hashlib.sha256(self.files[path]).hexdigest())+"  "+path
        else:raise AssertionError(script)
        return SimpleNamespace(stdout=out.encode())
    def assert_no_device_deletion(self,test):
        test.assertFalse(any("rm " in " ".join(cmd) or "uninstall" in cmd or "install" in cmd for cmd in self.commands))

class RestoreTests(unittest.TestCase):
    def archive(self,parent,entries):
        package=Path(parent)/"fixture.relaybackup"
        package.write_bytes(encrypted(payload(entries)))
        return package
    def test_dry_run_filter_and_apply(self):
        with tempfile.TemporaryDirectory() as folder:
            package=self.archive(folder,[("files/tree/photo.jpg",b"abc"),("files/notes.txt",b"read me"),
                ("apps/test/base.apk",b"x"),("files/login.txt",b"secret"),("files/data.zip",b"x")])
            fake=FakeAdb();target=AdbTarget("emulator-5554",fake)
            preview=plan(package,PASSWORD,100,target,"fixture")
            self.assertEqual(preview["excluded"],3);self.assertEqual(preview["restoreBytes"],10)
            self.assertFalse(fake.files)
            self.assertEqual(len(fake.dirs),1)
            result=apply(package,PASSWORD,100,folder,target,"fixture",preview,confirmed=True)
            self.assertEqual(result["status"],"verified-files-only");self.assertEqual(result["verified"],2)
            dest=preview["location"]["destination"]
            self.assertEqual(fake.files,{dest+"/tree/photo.jpg":b"abc",dest+"/notes.txt":b"read me"})
            self.assertEqual(len(list(Path(folder).iterdir())),1)
            fake.assert_no_device_deletion(self)
    def test_empty_approved_adb_tree_preserved(self):
        with tempfile.TemporaryDirectory() as folder:
            dirs=["files/tree","files/tree/Device","files/tree/Device/빈 폴더"]
            data={"scope":"user-selected-adb-tree","schema":1,"files":[],
                  "directories":[{"path":p,"observedEmpty":p==dirs[-1]} for p in dirs]}
            package=self.archive(folder,[("tree-index.json",json.dumps(data).encode())])
            fake=FakeAdb();target=AdbTarget("emulator-5554",fake)
            preview=plan(package,PASSWORD,10000,target,"fixture")
            result=apply(package,PASSWORD,10000,folder,target,"fixture",preview,confirmed=True)
            self.assertEqual(result["status"],"verified-files-only")
            self.assertIn(preview["location"]["destination"]+"/tree/Device/빈 폴더",fake.dirs)
            data["directories"].append({"path":"files/tree/.."})
            package=self.archive(folder,[("tree-index.json",json.dumps(data).encode())])
            with self.assertRaises((RestoreError,PackageError)):plan(package,PASSWORD,10000,target,"fixture")

    def test_no_approval_target_swap_existing_destination(self):
        with tempfile.TemporaryDirectory() as folder:
            package=self.archive(folder,[("files/doc.txt",b"abc")])
            fake=FakeAdb();target=AdbTarget("emulator-5554",fake)
            preview=plan(package,PASSWORD,100,target,"fixture")
            with self.assertRaises(RestoreError):apply(package,PASSWORD,100,folder,target,"fixture",preview)
            with self.assertRaises(RestoreError):apply(package,PASSWORD,100,folder,
                AdbTarget("emulator-5556",fake),"fixture",preview,confirmed=True)
            fake.dirs.add(preview["location"]["destination"])
            with self.assertRaises(subprocess.CalledProcessError):plan(package,PASSWORD,100,target,"fixture")
            self.assertFalse(fake.files)
            fake.assert_no_device_deletion(self)
    def test_hash_failure_no_cleanup_on_target(self):
        with tempfile.TemporaryDirectory() as folder:
            package=self.archive(folder,[("files/a.txt",b"x"),("files/b.txt",b"y")])
            fake=FakeAdb();fake.bad_hash=True;target=AdbTarget("emulator-5554",fake)
            preview=plan(package,PASSWORD,100,target,"fixture")
            result=apply(package,PASSWORD,100,folder,target,"fixture",preview,confirmed=True)
            self.assertEqual(result["status"],"partial-or-failed");self.assertEqual(result["verified"],0)
            self.assertEqual(len(fake.files),1)
            fake.assert_no_device_deletion(self)
    def test_insufficient_space_and_changed_package(self):
        with tempfile.TemporaryDirectory() as folder:
            package=self.archive(folder,[("files/doc.txt",b"original")])
            fake=FakeAdb();fake.free=0;target=AdbTarget("emulator-5554",fake)
            preview=plan(package,PASSWORD,100,target,"fixture")
            self.assertFalse(preview["capacityOk"])
            with self.assertRaises(RestoreError):apply(package,PASSWORD,100,folder,target,"fixture",preview,confirmed=True)
            fake.free=1
            preview=plan(package,PASSWORD,100,target,"fixture")
            package.write_bytes(encrypted(payload([("files/doc.txt",b"modified")])))
            result=apply(package,PASSWORD,100,folder,target,"fixture",preview,confirmed=True)
            self.assertEqual(result["status"],"partial-or-failed");self.assertFalse(fake.files)
            self.assertEqual(len(fake.dirs),1)
    def test_incremental_collision_and_unsafe(self):
        def records(*names):return {"records":[{"path":n,"bytes":0,"sha256":"x"} for n in names]}
        with self.assertRaises(RestoreError):build_file_plan(records("relay-incremental/index.bin","files/a.txt"))
        with self.assertRaises(RestoreError):build_file_plan(records("files/Foo.txt","files/foo.txt"))
        self.assertEqual(build_file_plan(records("files/private_token.txt","files/tree/.hidden.txt","files/a;bad.txt","files/com1.txt")),[])
if __name__=="__main__":unittest.main()
