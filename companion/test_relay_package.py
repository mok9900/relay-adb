import hashlib
import io
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest
import zlib
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from relay_package import PackageError, parse, stage_extract, verify

PASSWORD="synthetic-fixture-password"
def java_utf8(text):
    output=bytearray()
    raw=text.encode("utf-16-be")
    for offset in range(0,len(raw),2):
        cp=int.from_bytes(raw[offset:offset+2],"big")
        if 0<cp<128:output.append(cp)
        elif cp<0x800:output.extend((0xC0|(cp>>6),0x80|(cp&63)))
        else:output.extend((0xE0|(cp>>12),0x80|((cp>>6)&63),0x80|(cp&63)))
    return struct.pack(">H",len(output))+output

def payload(entries,wrong_hash=False):
    data=bytearray(struct.pack(">i",len(entries)))
    for name,contents in entries:
        data.extend(java_utf8(name));data.extend(struct.pack(">q",len(contents)));data.extend(contents)
        data.extend(b"x"*32 if wrong_hash else hashlib.sha256(contents).digest())
    return bytes(data)

def encrypted(plain,version=2,force_bad_deflate=False):
    header=struct.pack(">6sBBII16s8s",b"RLYBKP",version,0,600000,262144,os.urandom(16),os.urandom(8))
    aes=AESGCM(hashlib.pbkdf2_hmac("sha256",PASSWORD.encode(),header[16:32],600000,32))
    chunks=[plain[i:i+262144] for i in range(0,len(plain),262144)]+[b""]
    output=bytearray(header)
    for i,data in enumerate(chunks):
        stored=data
        if data and version==2:
            encoder=zlib.compressobj(1,zlib.DEFLATED,-15)
            compressed=encoder.compress(data)+encoder.flush()
            if len(compressed)<len(data):stored=compressed
            if force_bad_deflate and i==0:stored=compressed+b"garbage"
        fields=struct.pack(">ii",i,len(data))
        if version==2:fields+=struct.pack(">i",len(stored))
        output.extend(fields[4:]);output.extend(aes.encrypt(header[32:]+struct.pack(">i",i),stored,header+fields))
    return bytes(output)

class PackageTests(unittest.TestCase):
    def test_formats_and_unicode(self):
        entries=[("한글/emoji-😀.txt",b"a"*400000),("empty",b"")]
        for version in (1,2):
            archive=encrypted(payload(entries),version)
            result=parse(io.BytesIO(archive),PASSWORD,400000)
            self.assertEqual(result["version"],version)
            self.assertEqual(result["files"],2)
            self.assertEqual(result["bytes"],400000)
            self.assertEqual(result["records"][0]["path"],entries[0][0])
    def test_tamper_truncated_wrong_password_extra(self):
        raw=encrypted(payload([("file",b"fixture")]))
        corrupt=bytearray(raw);corrupt[50]^=1
        for data,pw in ((corrupt,PASSWORD),(raw[:-1],PASSWORD),(raw,PASSWORD+"x"),(raw+b"x",PASSWORD)):
            with self.assertRaises(PackageError):parse(io.BytesIO(data),pw,1000)
    def test_path_conflict_checksum_and_budget(self):
        for entries in ([("../escape",b"a")],[("a",b"a"),("a",b"b")],[("a/b",b"a"),("a",b"b")],
                        [("a",b"a"),("a/b",b"b")],[("a:b",b"a")],[("/abs",b"a")]):
            with self.assertRaises(PackageError):parse(io.BytesIO(encrypted(payload(entries))),PASSWORD,1000)
        with self.assertRaises(PackageError):parse(io.BytesIO(encrypted(payload([("a",b"x")],True))),PASSWORD,1000)
        with self.assertRaises(PackageError):parse(io.BytesIO(encrypted(payload([("a",b"x")]))),PASSWORD,0)
    def test_invalid_frame_and_deflate(self):
        raw=encrypted(payload([("a",b"z"*5000)]),force_bad_deflate=True)
        with self.assertRaises(PackageError):parse(io.BytesIO(raw),PASSWORD,5000)
        raw=bytearray(encrypted(payload([("a",b"z")])))
        raw[40:44]=struct.pack(">i",262145)
        with self.assertRaises(PackageError):parse(io.BytesIO(raw),PASSWORD,5000)
    def test_extract_commit_and_cleanup(self):
        with tempfile.TemporaryDirectory() as folder:
            parent=Path(folder); archive=parent/"fixture.relaybackup"
            archive.write_bytes(encrypted(payload([("reports/test.txt",b"abc")])))
            stage,result=stage_extract(archive,PASSWORD,3,parent)
            self.assertEqual((stage/"reports/test.txt").read_bytes(),b"abc")
            self.assertEqual(result["records"][0]["sha256"],hashlib.sha256(b"abc").hexdigest())
            baseline=set(parent.iterdir())
            for entries in ([("A",b"a"),("a",b"b")],[("A/x",b"a"),("a/y",b"b")],[("COM1.txt",b"x")]):
                archive.write_bytes(encrypted(payload(entries)))
                with self.assertRaises(PackageError):stage_extract(archive,PASSWORD,30,parent)
                self.assertEqual(set(parent.iterdir()),baseline)
            archive.write_bytes(encrypted(payload([("x",b"secret")]))[:-3])
            with self.assertRaises(PackageError):stage_extract(archive,PASSWORD,100,parent)
            self.assertEqual(set(parent.iterdir()),baseline)
    @unittest.skipUnless(shutil.which("java"),"JDK unavailable")
    def test_independent_jdk_wire_fixture(self):
        source=Path(__file__).resolve().with_name("RelayWireFixture.java")
        with tempfile.TemporaryDirectory() as folder:
            for version in ("1","2"):
                package=Path(folder)/f"v{version}.relaybackup"
                subprocess.run(["java",str(source),version,str(package)],check=True,timeout=60,
                               capture_output=True)
                result=verify(package,"한국어-wire-fixture-😀",300000)
                self.assertEqual(result["version"],int(version))
                self.assertEqual(result["files"],1)
                self.assertEqual(result["bytes"],300000)
                self.assertEqual(result["records"][0]["path"],"한글/fixture-😀.txt")
                self.assertEqual(result["records"][0]["sha256"],hashlib.sha256(b"X"*300000).hexdigest())
if __name__=="__main__":unittest.main()
