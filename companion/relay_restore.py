#!/usr/bin/env python3
"""Conservative ADB host restore into a new approved shared Download directory."""
import argparse
import getpass
import hashlib
import json
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import unicodedata
import warnings
from relay_package import PackageError, path_parts, portable_key, parse, stage_extract

SERIAL=re.compile(r"[A-Za-z0-9_.:\-\[\]]{1,128}")
LABEL=re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
EXTENSIONS=set("""jpg jpeg png webp heic heif gif bmp tiff dng mp4 m4v mov webm mkv avi 3gp
mp3 wav m4a aac ogg opus flac amr pdf doc docx xls xlsx ppt pptx odt ods odp txt csv md srt""".split())
SENSITIVE=re.compile(r"credential|password|passphrase|passwd|keystore|keychain|private.?key|token|cookie|session|auth|secret|recovery|login|backup|암호|비밀번호|인증|토큰|쿠키|보안키|복구키",re.I)
UNSAFE=set("\\:;\x60$|&<>\"'*?%")
class RestoreError(RuntimeError): pass
def need(value,reason):
    if not value:raise RestoreError(reason)

def shared_relative(name):
    if not name.startswith("files/"):return None
    relative=name[len("files/"):]
    try:
        parts,_=path_parts(relative)
        need(len(relative.encode("utf-8"))<=900,"path too long")
        for p in parts:
            normalized=unicodedata.normalize("NFKC",p)
            portable_key(p)
            portable_key(normalized)
            need(normalized and normalized==normalized.strip() and not normalized.startswith(".") and
                 not normalized.endswith(".") and "/" not in normalized and
                 not any(c in UNSAFE or unicodedata.category(c) in ("Cc","Cf") for c in normalized)
                 and not SENSITIVE.search(normalized),"ambiguous or sensitive path")
        need(parts[-1].rsplit(".",1)[-1].lower() in EXTENSIONS and "." in parts[-1],"excluded file type")
        return relative
    except (PackageError,RestoreError,UnicodeError):return None

def build_file_plan(result):
    need(not any(r["path"]=="relay-incremental/index.bin" for r in result["records"]),
         "incremental restore requires resolved full package; do not apply a delta alone")
    selected=[];aliases={};dirs={}
    for record in result["records"]:
        relative=shared_relative(record["path"])
        if relative is None:continue
        parts=relative.split("/")
        key="/".join(portable_key(p) for p in parts)
        need(key not in aliases and key not in dirs,"destination filename collision")
        aliases[key]=relative
        for i in range(1,len(parts)):
            a="/".join(portable_key(p) for p in parts[:i]);parent="/".join(parts[:i])
            need(a not in aliases and (a not in dirs or dirs[a]==parent),"destination directory collision")
            dirs[a]=parent
        selected.append({**record,"relative":relative})
    return selected

class AdbTarget:
    def __init__(self,serial,run=subprocess.run,timeout=3600):
        need(bool(SERIAL.fullmatch(serial)),"explicit valid ADB serial required")
        need(timeout>0,"positive transfer timeout required")
        self.serial=serial;self.run=run;self.timeout=timeout
    def adb(self,*args,stdin=None,timeout=30):
        r=self.run(["adb","-s",self.serial,*args],stdin=stdin,check=True,
                   capture_output=True,timeout=timeout)
        return r.stdout.decode("utf-8","strict").strip()
    def shell(self,command,stdin=None,timeout=30):
        return self.adb("shell","-T",command,stdin=stdin,timeout=timeout)
    def user(self):
        need(self.adb("get-state")=="device","target not ready")
        text=self.shell("am get-current-user")
        need(re.fullmatch(r"0|[1-9][0-9]{0,8}",text),"invalid/unknown Android user")
        return int(text)
    def directory(self,path):
        quoted=shlex.quote(path)
        # Require expected canonical path; reject symlink components.
        actual=self.shell("test -d "+quoted+" && test ! -L "+quoted+" && readlink -f "+quoted)
        need(actual==path,"target directory not exact canonical location")
    def free_bytes(self,path):
        raw=self.shell("df -k "+shlex.quote(path))
        lines=raw.splitlines()
        need(len(lines)==2,"unknown free space")
        # Android toybox df output uses: Filesystem 1K-blocks Used Available Use% Mounted on.
        fields=lines[-1].split()
        need(len(fields)>=6 and fields[3].isdigit(),"unknown free space")
        return int(fields[3])*1024
    def inspect(self,label):
        need(bool(LABEL.fullmatch(label)),"safe new folder label required")
        user=self.user();base=f"/storage/emulated/{user}/Download"
        self.directory(base)
        destination=f"{base}/RelayRestore-{label}"
        q=shlex.quote(destination)
        need(self.shell("test ! -e "+q+" && test ! -L "+q+" && printf ABSENT")=="ABSENT",
             "destination exists or cannot be validated")
        return {"user":user,"base":base,"destination":destination,"freeBytes":self.free_bytes(base)}
    def mkdir_new(self,path,user):
        need(self.user()==user,"current user changed")
        quoted=shlex.quote(path)
        # No -p: existing path causes failure. No removal or overwrite.
        self.shell("mkdir "+quoted)
        self.directory(path)
    def push_new(self,local,destination,digest,length,user):
        need(self.user()==user,"current user changed")
        self.directory(destination.rsplit("/",1)[0])
        p=shlex.quote(destination)
        # Shell noclobber plus explicit existence checks. Stream binary over official ADB shell.
        # Trusted device only: external concurrent mutation of shared folders cannot be locked by ADB.
        with open(local,"rb") as stream:
            self.shell("set -C; test ! -e "+p+" && test ! -L "+p+" && cat > "+p,
                       stdin=stream,timeout=self.timeout)
        need(self.user()==user,"current user changed after transfer")
        self.directory(destination.rsplit("/",1)[0])
        actual=self.shell("test -f "+p+" && test ! -L "+p+" && stat -c %s "+p)
        need(actual==str(length),"restored size differs")
        raw=self.shell("test -f "+p+" && test ! -L "+p+" && sha256sum "+p,timeout=self.timeout)
        need(re.match(r"^[0-9a-fA-F]{64}\s",raw) and raw[:64].lower()==digest,
             "restored SHA-256 differs")

def tree_directories(index,records):
    if index is None:return []
    try:
        meta=json.loads(index)
        need(meta["schema"]==1 and meta["scope"] in ("user-selected-adb-tree","user-selected-saf-tree"),"invalid tree scope")
        rows=meta["directories"]
        need(isinstance(rows,list) and isinstance(meta["files"],list) and len(rows)<=100000,"invalid directory count")
        expected={r["path"]:r["bytes"] for r in records if r["path"].startswith("files/tree/")}
        declared={r["path"]:r["size"] for r in meta["files"]}
        need(len(declared)==len(meta["files"]) and declared==expected,"file manifest mismatch")
        names={d["path"] for d in rows}
        need(len(names)==len(rows) and "files/tree" in names,"invalid directories")
        aliases=set()
        for path in names|set(expected):
            parts,_=path_parts(path)
            key="/".join(portable_key(p) for p in parts)
            need(key not in aliases and (path=="files/tree" or path.rsplit("/",1)[0] in names),"invalid tree hierarchy")
            aliases.add(key)
        need(names.isdisjoint(expected),"directory file collision")
        parents={path.rsplit("/",1)[0] for path in names|set(expected)}
        need(all(row.get("observedEmpty") is not True or row["path"] not in parents for row in rows),"invalid empty directory")
        # The same name, length, normalization and private-data checks apply to empty folders.
        return sorted((path[6:] for path in names if path.startswith("files/tree") and
                       shared_relative(path+"/dir.txt") is not None),key=lambda p:(p.count("/"),p))
    except (ValueError,KeyError,TypeError,RecursionError,UnicodeError) as exc:
        raise RestoreError("invalid tree index") from exc

def plan(package,password,max_bytes,target,label):
    with open(package,"rb") as raw:result=parse(raw,password,max_bytes,include_tree=True)
    folders=tree_directories(result.get("treeIndex"),result["records"])
    selected=build_file_plan(result)
    location=target.inspect(label)
    byte_total=sum(r["bytes"] for r in selected)
    return {"directories":folders,"targetSerial":target.serial,"archiveFiles":result["files"],"selected":selected,"excluded":result["files"]-len(selected),
            "restoreBytes":byte_total,"location":location,"capacityOk":byte_total<=location["freeBytes"]}

def apply(package,password,max_bytes,staging_parent,target,label,approved_plan,*,confirmed=False):
    need(confirmed,"restore not explicitly approved")
    need(approved_plan["capacityOk"] and (approved_plan["selected"] or approved_plan["directories"]),"no eligible files or insufficient capacity")
    need(target.serial==approved_plan["targetSerial"],"target serial changed")
    stage,result=stage_extract(package,password,max_bytes,staging_parent)
    verified=0;attempted=False
    try:
        need(build_file_plan(result)==approved_plan["selected"],"archive changed since approved plan")
        index=stage/"tree-index.json"
        if index.is_file():need(index.stat().st_size<=32_000_000,"tree index exceeds size limit")
        folders=tree_directories(index.read_bytes() if index.is_file() else None,result["records"])
        need(folders==approved_plan["directories"],"directory plan changed")
        location=target.inspect(label)
        need(location["destination"]==approved_plan["location"]["destination"] and
             location["user"]==approved_plan["location"]["user"],"target changed since plan")
        need(approved_plan["restoreBytes"]<=location["freeBytes"],"insufficient target space")
        root=location["destination"];user=location["user"]
        attempted=True;target.mkdir_new(root,user);dirs={root}
        for folder in folders:
            path=root+"/"+folder
            target.mkdir_new(path,user);dirs.add(path)
        for record in approved_plan["selected"]:
            parts=record["relative"].split("/")
            for i in range(1,len(parts)):
                path=root+"/"+"/".join(parts[:i])
                if path not in dirs:
                    target.mkdir_new(path,user);dirs.add(path)
            local=stage.joinpath(*record["path"].split("/"))
            # Private stage was authenticated and independently read back by stage_extract.
            target.push_new(local,root+"/"+record["relative"],record["sha256"],record["bytes"],user)
            verified+=1
        return {"status":"verified-files-only","verified":verified,
                "planned":len(approved_plan["selected"]),"destination":root}
    except (OSError,UnicodeError,RestoreError,subprocess.SubprocessError) as exc:
        return {"status":"partial-or-failed","verified":verified,"planned":len(approved_plan["selected"]),
            "destination":approved_plan["location"]["destination"],"destinationCreationAttempted":attempted,
            "reason":str(exc) if isinstance(exc,RestoreError) else type(exc).__name__,
            "note":"No device deletion attempted; inspect any partial folder. Use a different new destination for a later attempt."}
    finally:
        # Only the temporary host stage created by stage_extract, never a device path.
        shutil.rmtree(stage)

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package",type=Path)
    parser.add_argument("--serial",required=True)
    parser.add_argument("--label",required=True,help="New folder under current user's Download")
    parser.add_argument("--max-bytes",type=int,required=True)
    parser.add_argument("--transfer-timeout",type=int,default=3600)
    parser.add_argument("--confirm-read-only",action="store_true")
    parser.add_argument("--apply",action="store_true",help="After dry run and interactive approval, write selected files")
    parser.add_argument("--staging-parent",type=Path)
    args=parser.parse_args()
    if not args.confirm_read_only or (args.apply and args.staging_parent is None):
        parser.error("Explicit read-only authorization and private staging parent (for apply) required")
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error",getpass.GetPassWarning)
            password=getpass.getpass("Recovery password: ")
        target=AdbTarget(args.serial,timeout=args.transfer_timeout)
        preview=plan(args.package,password,args.max_bytes,target,args.label)
        # User reviews exact file names on their local private console before approving.
        print(json.dumps({**{k:v for k,v in preview.items() if k!="targetSerial"},"selected":[{"relative":r["relative"],"bytes":r["bytes"]}
            for r in preview["selected"]]},ensure_ascii=False,indent=2))
        if args.apply:
            print("Review actual selected file contents yourself: names and extensions cannot establish safety.")
            print("Use only your authorized trusted device; ensure other apps do not modify the destination.")
            print("This creates a new shared folder; files may contain sensitive content. No app installation or private-data restore.")
            if input("Type RESTORE to approve these files, device and destination: ")!="RESTORE":
                parser.error("Restore cancelled")
            report=apply(args.package,password,args.max_bytes,args.staging_parent,target,args.label,preview,confirmed=True)
            print(json.dumps(report,indent=2))
            if report["status"]!="verified-files-only":raise SystemExit(1)
    except (OSError,UnicodeError,EOFError,getpass.GetPassWarning,PackageError,RestoreError,subprocess.SubprocessError) as exc:
        parser.error(str(exc) if isinstance(exc,(RestoreError,PackageError)) else type(exc).__name__)
if __name__=="__main__":
    main()
