#!/usr/bin/env python3
"""Verify or extract an encrypted Relay portable package into a new private local stage."""
import argparse
import getpass
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import shutil
import struct
import tempfile
import unicodedata
import zlib
import warnings

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

CHUNK = 256 * 1024
ITERATIONS = 600_000
MAX_ENTRIES = 100_000
MAX_PATH_CHARS = 8_000_000
MAX_SEQ = 2**31 - 1
MAX_LONG = 2**63 - 1

class PackageError(ValueError):
    pass

def require(condition, reason):
    if not condition:
        raise PackageError(reason)

def read_exact(stream, n):
    # Every caller bounds n before entry. Handle short reads without buffering whole file.
    require(0 <= n <= CHUNK + 16, "invalid read length")
    result = bytearray()
    while len(result) < n:
        chunk = stream.read(n - len(result))
        require(bool(chunk), "truncated archive")
        result.extend(chunk)
    return bytes(result)

def decode_mutf8(encoded):
    # Java DataOutputStream.writeUTF encodes UTF-16 units (not standard UTF-8).
    units = bytearray()
    pos = 0
    while pos < len(encoded):
        a = encoded[pos]; pos += 1
        if 0 < a < 0x80:
            cp = a
        elif 0xC0 <= a <= 0xDF:
            require(pos < len(encoded), "truncated modified UTF-8")
            b = encoded[pos]; pos += 1
            require(b & 0xC0 == 0x80, "invalid modified UTF-8")
            cp = ((a & 0x1F) << 6) | (b & 0x3F)
            require(cp == 0 or cp >= 0x80, "noncanonical modified UTF-8")
        elif 0xE0 <= a <= 0xEF:
            require(pos + 1 < len(encoded), "truncated modified UTF-8")
            b,c = encoded[pos:pos+2]; pos += 2
            require(b & 0xC0 == 0x80 and c & 0xC0 == 0x80, "invalid modified UTF-8")
            cp = ((a & 0xF) << 12) | ((b & 0x3F) << 6) | (c & 0x3F)
            require(cp >= 0x800, "noncanonical modified UTF-8")
        else:
            raise PackageError("invalid modified UTF-8")
        units.extend(cp.to_bytes(2, "big"))
    try:
        return units.decode("utf-16-be", "strict")
    except UnicodeDecodeError:
        raise PackageError("invalid Unicode surrogate") from None

def path_parts(path):
    chars = len(path.encode("utf-16-be")) // 2
    parts = path.split("/")
    require(1 <= chars <= 1024 and len(parts) <= 32 and
            all(p and p not in (".", "..") for p in parts) and
            all(ord(c) >= 32 and ord(c) != 127 and c not in ("\\", ":") for c in path),
            "invalid path")
    return parts, chars

def portable_key(part):
    # Block Win32 device names, ADS, alternate aliases and ambiguous names.
    require(not any(c in '<>:"\\|?*' for c in part) and
            not part.endswith((".", " ")) and
            not re.fullmatch(r"(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]|CONIN\$|CONOUT\$)(\..*)?",
                             part, re.IGNORECASE),
            "path not safe for cross-platform extraction")
    # Also reject path separator introduced by normalization and bound component byte length.
    key = unicodedata.normalize("NFC", part).casefold()
    require(len(part.encode("utf-8")) <= 255 and len(part.encode("utf-16-be")) // 2 <= 255,
            "path component too long")
    return key

class Frames:
    def __init__(self, raw, password):
        self.raw = raw
        self.header = read_exact(raw,40)
        magic, self.version, flags, rounds, chunk, salt, nonce = struct.unpack(">6sBBII16s8s", self.header)
        require(magic == b"RLYBKP" and self.version in (1,2) and flags == 0 and rounds == ITERATIONS
                and chunk == CHUNK, "unsupported package format")
        require(len(password.encode("utf-16-be")) // 2 >= 12, "recovery password too short")
        self.aes = AESGCM(hashlib.pbkdf2_hmac("sha256",password.encode("utf-8"),salt,ITERATIONS,32))
        self.nonce = nonce
        self.seq = 0
        self.clear = b""
        self.offset = 0
        self.ended = False
    def next(self):
        if self.ended: return False
        require(self.seq < MAX_SEQ, "too many frames")
        self.seq += 1
        seq = self.seq - 1
        n = struct.unpack(">i",read_exact(self.raw,4))[0]
        require(0 <= n <= CHUNK, "invalid frame length")
        stored = struct.unpack(">i",read_exact(self.raw,4))[0] if self.version == 2 else n
        require(stored == 0 if n == 0 else 1 <= stored <= n, "invalid stored frame length")
        aad = self.header + struct.pack(">ii",seq,n)
        if self.version == 2: aad += struct.pack(">i",stored)
        try:
            data = self.aes.decrypt(self.nonce + struct.pack(">i",seq),read_exact(self.raw, stored+16),aad)
        except InvalidTag:
            raise PackageError("authentication failed") from None
        if stored != n:
            decoder = zlib.decompressobj(-zlib.MAX_WBITS)
            try:
                # n+1 makes expansion beyond the authenticated declaration detectable.
                data = decoder.decompress(data,n+1)
            except zlib.error:
                raise PackageError("invalid compressed data") from None
            require(len(data)==n and decoder.eof and not decoder.unused_data and
                    not decoder.unconsumed_tail, "invalid compressed size or trailing stream")
        if n == 0:
            require(self.raw.read(1)==b"", "trailing archive data")
            self.ended = True; self.clear = b""; self.offset = 0
            return False
        require(len(data)==n, "frame plaintext length mismatch")
        self.clear = data; self.offset = 0
        return True
    def read(self,n):
        require(0<=n<=CHUNK, "invalid frame read length")
        if n == 0: return b""
        if self.offset == len(self.clear) and not self.next(): return b""
        end = min(self.offset+n,len(self.clear))
        data=self.clear[self.offset:end];self.offset=end
        return data
    def exact(self,n):
        return read_exact(self,n)

def parse(raw, password, max_bytes, stage=None, *, include_tree=False):
    """Return verified records; stage, if supplied, must be an exclusively owned empty directory."""
    require(isinstance(max_bytes,int) and 0 <= max_bytes <= MAX_LONG,"invalid approved size limit")
    frames = Frames(raw,password)
    count = struct.unpack(">i",frames.exact(4))[0]
    require(0 <= count <= MAX_ENTRIES,"invalid entry count")
    names=set(); directories=set(); folded={}; folded_dirs={}; total=0; path_chars=0
    records=[]
    tree_index=None
    for _ in range(count):
        name_len=struct.unpack(">H",frames.exact(2))[0]
        name=decode_mutf8(frames.exact(name_len))
        parts,chars=path_parts(name);path_chars+=chars
        require(path_chars<=MAX_PATH_CHARS,"metadata size limit")
        require(name not in names and name not in directories,"entry collision")
        names.add(name)
        for i in range(1,len(parts)):
            parent="/".join(parts[:i])
            require(parent not in names,"file/directory conflict")
            directories.add(parent)
        if stage is not None:
            alias="/".join(portable_key(p) for p in parts)
            require(alias not in folded and alias not in folded_dirs,"case/normalization collision")
            folded[alias]=name
            for i in range(1,len(parts)):
                a="/".join(portable_key(p) for p in parts[:i]);parent="/".join(parts[:i])
                require(a not in folded and (a not in folded_dirs or folded_dirs[a]==parent),"directory alias collision")
                folded_dirs[a]=parent
        length=struct.unpack(">q",frames.exact(8))[0]
        require(0<=length<=max_bytes-total,"approved size limit exceeded")
        total+=length
        digest=hashlib.sha256()
        handle=None
        try:
            if stage is not None:
                target=stage.joinpath(*parts)
                target.parent.mkdir(mode=0o700, parents=True,exist_ok=True)
                # Stage created privately, every file exclusive; no overwrite.
                fd=os.open(target,os.O_WRONLY|os.O_CREAT|os.O_EXCL|getattr(os,"O_NOFOLLOW",0)|getattr(os,"O_BINARY",0),0o600)
                handle=os.fdopen(fd,"wb")
            capture=include_tree and name=="tree-index.json"
            if capture:
                require(length<=32_000_000,"tree index exceeds size limit")
                tree_index=bytearray()
            remaining=length
            while remaining:
                chunk=frames.exact(min(remaining,64*1024))
                digest.update(chunk)
                if capture:tree_index.extend(chunk)
                if handle is not None:handle.write(chunk)
                remaining-=len(chunk)
            expected=frames.exact(32)
            require(hmac.compare_digest(digest.digest(),expected),"entry checksum mismatch")
        finally:
            if handle is not None:handle.close()
        records.append({"path":name,"bytes":length,"sha256":digest.hexdigest()})
    require(frames.read(1)==b"","unexpected payload data")
    result={"version":frames.version,"files":count,"bytes":total,"records":records}
    if tree_index is not None:result["treeIndex"]=tree_index
    return result

def verify(package,password,max_bytes):
    with open(package,"rb") as raw:
        return parse(raw,password,max_bytes)

def stage_extract(package,password,max_bytes,parent):
    """Create unique private staging directory; only return path after full authentication."""
    parent=Path(parent).expanduser()
    require(parent.is_dir() and not parent.is_symlink(),"existing private staging parent required")
    stage=Path(tempfile.mkdtemp(prefix=".relay-stage-",dir=parent))
    try:
        with open(package,"rb") as raw:
            result=parse(raw,password,max_bytes,stage)
        for record in result["records"]:
            f=stage.joinpath(*record["path"].split("/"))
            digest=hashlib.sha256()
            with f.open("rb") as stream:
                while True:
                    chunk=stream.read(64*1024)
                    if not chunk:break
                    digest.update(chunk)
            require(f.stat().st_size==record["bytes"] and digest.hexdigest()==record["sha256"],
                    "staging verification failed")
        return stage,result
    except BaseException:
        # Only delete the directory just created by this process; never parent or target paths.
        shutil.rmtree(stage)
        raise

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    commands=parser.add_subparsers(dest="command",required=True)
    for op in ("verify","extract"):
        p=commands.add_parser(op)
        p.add_argument("package",type=Path)
        p.add_argument("--max-bytes",type=int,required=True,help="Maximum approved plaintext bytes")
        if op=="extract":
            p.add_argument("--staging-parent",type=Path,required=True)
            p.add_argument("--confirm-private-plaintext-staging",action="store_true")
    args=parser.parse_args()
    if args.command=="extract" and not args.confirm_private_plaintext_staging:
        parser.error("Explicit approval for plaintext staging required")
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            password=getpass.getpass("Recovery password (not stored): ")
    except (EOFError, getpass.GetPassWarning):
        parser.error("A private interactive password prompt is required")
    try:
        if args.command=="verify":
            result=verify(args.package,password,args.max_bytes)
            summary={k:v for k,v in result.items() if k!="records"}
        else:
            stage,result=stage_extract(args.package,password,args.max_bytes,args.staging_parent)
            summary={k:v for k,v in result.items() if k!="records"};summary["stage"]=str(stage)
        print(json.dumps(summary,indent=2))
    except (PackageError,OSError,UnicodeError) as error:
        # Never display actual archive names, paths, password or underlying exception text.
        parser.error(str(error) if isinstance(error,PackageError) else "Local read/write or encoding failed")
    finally:
        del password

if __name__=="__main__":
    main()
