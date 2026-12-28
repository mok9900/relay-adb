#!/usr/bin/env python3
"""Local Android Studio AVD snapshot management; never exports or uploads snapshots."""
import argparse
import datetime
import json
import re
import subprocess
import uuid
import os
import socket
from pathlib import Path

SERIAL = re.compile(r"emulator-[0-9]{1,5}")
LABEL = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,47}")
# Official command: adb -s emulator-XXXX emu avd snapshot {list|save name}
# Fail closed on ambiguous console output rather than guessing that a name is free.
HEADER = re.compile(r"ID\s+TAG\s+VM SIZE\s+DATE\s+VM CLOCK", re.I)
ROW = re.compile(r"\s*(\S+)\s+(.*?)\s+(\d+(?:\.\d+)?\s*[KMGT]?B?)\s+\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\s+\S+\s*", re.I)
EMPTY = re.compile(r"(?:No snapshots(?: available| found| present)?\.?|No snapshot available\.?|There are no snapshots\.?|There is no snapshot available\.?|File .+ contains no snapshots yet\.)", re.I)

def _console_payload(stdout):
    lines = [line.strip() for line in stdout.splitlines() if line.strip()]
    if not lines or lines[-1] != "OK" or any(line.startswith("KO") for line in lines):
        raise RuntimeError("Emulator console failed or returned no success marker")
    return lines[:-1]

def parse_snapshot_list(stdout):
    rows = _console_payload(stdout)
    output = []
    saw_header = False
    for row in rows:
        if EMPTY.fullmatch(row):
            if saw_header or output:
                raise RuntimeError("Contradictory snapshot list")
            saw_header = True
        elif row.lower().startswith("list of snapshots present"):
            continue
        elif HEADER.fullmatch(row):
            saw_header = True
        else:
            if not saw_header:
                raise RuntimeError("Unsupported snapshot listing format")
            match = ROW.fullmatch(row)
            if not match or not match.group(2):
                raise RuntimeError("Unsupported snapshot row format")
            output.append(match.group(2))
    if not saw_header or len(output) != len(set(output)):
        raise RuntimeError("Unverified snapshot inventory")
    return output

def read_console_response(stream):
    lines=[]; size=0
    while True:
        line=stream.readline(8193)
        if not line or len(line)>8192: raise RuntimeError("Incomplete emulator console response")
        size+=len(line)
        if size>1024*1024: raise RuntimeError("Oversized emulator console response")
        decoded=line.decode("utf-8","strict").strip()
        lines.append(decoded)
        if decoded=="OK" or decoded.startswith("KO"): return "\n".join(lines)

def local_console(serial,command,timeout=30):
    """Official localhost console, explicit opt-in; use existing authentication token only.
    Never disable auth, log tokens, access a remote address, or accept arbitrary console commands."""
    if not SERIAL.fullmatch(serial): raise ValueError("Invalid local emulator serial")
    port=int(serial.split("-")[1])
    if port not in range(5554,5586): raise ValueError("Console port outside official local range")
    if command!="avd snapshot list" and not re.fullmatch(r"avd snapshot save relay-[A-Za-z0-9_-]{1,80}",command):
        raise ValueError("Unsupported snapshot console command")
    with socket.create_connection(("127.0.0.1",port),timeout=15) as conn:
        conn.settimeout(timeout)
        with conn.makefile("rwb",buffering=0) as stream:
            greeting=read_console_response(stream)
            if "Android Console:" not in greeting: raise RuntimeError("Not an Android emulator console")
            _console_payload(greeting)
            if "Authentication required" in greeting:
                candidates=[Path.home()/".emulator_console_auth_token"]
                for variable in ("ANDROID_EMULATOR_HOME","ANDROID_USER_HOME"):
                    if os.environ.get(variable): candidates.append(Path(os.environ[variable])/".emulator_console_auth_token")
                matches=[p for p in candidates if str(p) in greeting and p.is_file()]
                # The server's displayed path must match an independently known local token path.
                # Do not follow server-provided arbitrary paths or try unrelated credentials.
                if not matches: raise RuntimeError("Authorized local console token unavailable")
                with matches[0].open("rb") as f: token=f.read(513).strip()
                if not re.fullmatch(rb"[A-Za-z0-9_+/=\-]{8,512}",token):raise RuntimeError("Invalid local console token")
                stream.write(b"auth "+token+b"\n")
                _console_payload(read_console_response(stream))
            stream.write(command.encode("ascii")+b"\n")
            return read_console_response(stream)

class SnapshotManager:
    def __init__(self, serial, run=subprocess.run, name_factory=None, use_local_console=False, local=local_console):
        if not SERIAL.fullmatch(serial):
            raise ValueError("Select a local emulator-NNNN serial explicitly")
        self.serial = serial
        self.use_local_console=use_local_console
        self.local=local
        self.run = run
        self.name_factory = name_factory or (lambda label: f"relay-{label}-{uuid.uuid4().hex[:16]}")
    def adb(self, *args, timeout=30):
        result = self.run(["adb", "-s", self.serial, *args], check=True, capture_output=True,
                          text=True, timeout=timeout)
        return result.stdout.strip()
    def require_emulator(self):
        if self.adb("get-state") != "device":
            raise RuntimeError("Emulator not ready")
        if self.adb("shell", "getprop", "ro.kernel.qemu") != "1":
            raise RuntimeError("Target has no verified emulator kernel property")
    def snapshot_command(self,*parts,timeout=30):
        if self.use_local_console:
            return self.local(self.serial,"avd snapshot "+" ".join(parts),timeout)
        return self.adb("emu","avd","snapshot",*parts,timeout=timeout)
    def names(self):
        self.require_emulator()
        return parse_snapshot_list(self.snapshot_command("list"))
    def compatibility(self):
        self.require_emulator()
        api = int(self.adb("shell", "getprop", "ro.build.version.sdk"))
        abi = self.adb("shell", "getprop", "ro.product.cpu.abilist").split(",")
        props = {"androidVersion": "ro.build.version.release", "systemImageBuild": "ro.build.id",
                 "systemImageIncremental": "ro.build.version.incremental"}
        info = {"apiLevel": api, "abis": [value.strip() for value in abi if value.strip()]}
        for field, prop in props.items():
            info[field] = self.adb("shell", "getprop", prop) or None
        # Version of installed host binary, not necessarily running emulator; explicitly label.
        try:
            host = self.run(["emulator", "-version"], check=True, capture_output=True, text=True, timeout=15)
            version_text = host.stdout + "\n" + host.stderr
            version = re.search(r"Android emulator version\s+([0-9.]+)", version_text, re.I)
            info["hostEmulatorBinaryVersion"] = version.group(1) if version else None
        except (OSError, subprocess.SubprocessError):
            info["hostEmulatorBinaryVersion"] = None
        info["scope"] = "local AVD compatibility hints; not a proof of cross-AVD portability"
        return info
    def list(self):
        return {"snapshotNames": self.names(), "compatibility": self.compatibility()}
    def save(self, label, *, confirmed=False):
        if not confirmed:
            raise ValueError("Explicit local snapshot approval required")
        if not LABEL.fullmatch(label) or label.lower() in {"default_boot", "default-boot"}:
            raise ValueError("Use a safe non-reserved snapshot label")
        name = self.name_factory(label)
        if not re.fullmatch(r"relay-[A-Za-z0-9_-]{1,80}", name):
            raise ValueError("Unsafe generated name")
        existing = self.names()
        if name in existing:
            raise RuntimeError("Snapshot already exists; never overwrite")
        info = self.compatibility()
        # Check again just before saving. Random suffix minimizes concurrent collision risk.
        if name in self.names():
            raise RuntimeError("Snapshot already exists; never overwrite")
        response = self.snapshot_command("save",name,timeout=1800)
        _console_payload(response)
        current = self.names()
        if name not in current or not set(existing).issubset(current):
            raise RuntimeError("Snapshot inventory did not verify; do not retry blindly")
        return {"snapshotName": name, "label": label, "verifiedInConsoleList": True,
                "createdAtUtc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                "compatibility": info, "scope": "Host-local only; restore boot not tested"}

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subs = parser.add_subparsers(dest="command", required=True)
    for command in ("snapshot-list", "snapshot-save"):
        sub = subs.add_parser(command)
        sub.add_argument("--serial", required=True)
        sub.add_argument("--local-console",action="store_true",help="Explicitly use official authenticated localhost emulator console (no credential disclosure)")
        if command == "snapshot-list":
            sub.add_argument("--confirm-read-only", action="store_true")
        else:
            sub.add_argument("--label", required=True)
            sub.add_argument("--confirm-local-snapshot", action="store_true",
                help="Approve saving the full emulator state locally, including any sensitive state already inside it")
    args = parser.parse_args()
    try:
        mgr = SnapshotManager(args.serial,use_local_console=args.local_console)
        if args.command == "snapshot-list":
            if not args.confirm_read_only:
                raise ValueError("Read-only authorization required")
            result = mgr.list()
        else:
            result = mgr.save(args.label, confirmed=args.confirm_local_snapshot)
        print(json.dumps(result, indent=2))
    except (ValueError, RuntimeError, OSError, subprocess.SubprocessError) as exc:
        # No raw paths, console credentials or target serial printed.
        parser.error("Snapshot operation failed: " + type(exc).__name__)
if __name__ == "__main__":
    main()
