#!/usr/bin/env python3
"""Local Android Studio AVD snapshot management; never exports or uploads snapshots."""
import argparse
import datetime
import json
import re
import subprocess
import uuid

SERIAL = re.compile(r"emulator-[0-9]{1,5}")
LABEL = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,47}")
# Official command: adb -s emulator-XXXX emu avd snapshot {list|save name}
# Fail closed on ambiguous console output rather than guessing that a name is free.
HEADER = re.compile(r"ID\s+TAG\s+VM SIZE\s+DATE\s+VM CLOCK", re.I)
ROW = re.compile(r"\s*(\S+)\s+(.*?)\s+(\d+(?:\.\d+)?\s*[KMGT]?B?)\s+\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\s+\S+\s*", re.I)
EMPTY = re.compile(r"(?:No snapshots(?: available| found| present)?\.?|No snapshot available\.?|There are no snapshots\.?|File .+ contains no snapshots yet\.)", re.I)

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

class SnapshotManager:
    def __init__(self, serial, run=subprocess.run, name_factory=None):
        if not SERIAL.fullmatch(serial):
            raise ValueError("Select a local emulator-NNNN serial explicitly")
        self.serial = serial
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
    def names(self):
        self.require_emulator()
        return parse_snapshot_list(self.adb("emu", "avd", "snapshot", "list"))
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
        response = self.adb("emu", "avd", "snapshot", "save", name, timeout=1800)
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
        if command == "snapshot-list":
            sub.add_argument("--confirm-read-only", action="store_true")
        else:
            sub.add_argument("--label", required=True)
            sub.add_argument("--confirm-local-snapshot", action="store_true",
                help="Approve saving the full emulator state locally, including any sensitive state already inside it")
    args = parser.parse_args()
    try:
        mgr = SnapshotManager(args.serial)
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
