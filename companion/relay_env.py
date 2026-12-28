#!/usr/bin/env python3
"""Read-only host compatibility scanner. Never reads account, token or identity data."""
import argparse
import json
import re
import subprocess

PROPS = {
    "model": "ro.product.model",
    "manufacturer": "ro.product.manufacturer",
    "apiLevel": "ro.build.version.sdk",
    "androidVersion": "ro.build.version.release",
    "abis": "ro.product.cpu.abilist",
    "securityPatch": "ro.build.version.security_patch",
}

def scan(serial, run=subprocess.run):
    if not re.fullmatch(r"[A-Za-z0-9_.:\-\[\]]{1,128}", serial):
        raise ValueError("Invalid serial")
    def adb(*args):
        result = run(["adb", "-s", serial, *args], check=True,
                     capture_output=True, text=True, timeout=30)
        return result.stdout.strip()
    if adb("get-state") != "device":
        raise RuntimeError("Device not ready")
    info = {name: adb("shell", "getprop", prop) for name, prop in PROPS.items()}
    info["apiLevel"] = int(info["apiLevel"])
    info["abis"] = [x.strip() for x in info["abis"].split(",") if x.strip()]
    info["displaySize"] = adb("shell", "wm", "size")
    info["displayDensity"] = adb("shell", "wm", "density")
    info["storage"] = adb("shell", "df", "-k", "/data")
    info["scope"] = "read-only compatibility scan, no app data, no serial stored"
    return info

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Select your authorized ADB device explicitly")
    parser.add_argument("--confirm-read-only", action="store_true", help="Confirm the selected device is yours to inspect")
    args = parser.parse_args()
    if not args.confirm_read_only:
        parser.error("Explicit authorization flag required")
    try:
        print(json.dumps(scan(args.serial), ensure_ascii=False, indent=2))
    except (ValueError, RuntimeError, OSError, subprocess.SubprocessError) as e:
        parser.error(f"Compatibility scan failed: {type(e).__name__}")

if __name__ == "__main__":
    main()
