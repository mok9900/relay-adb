#!/usr/bin/env python3
"""Sign a Relay APK locally or in CI. Never create or rotate the production identity."""
import argparse
import base64
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
REPO = "mok9900/relay-adb"
PROD = "kr.dot.relay"


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def run(*args, password=None, data=None):
    env = {k: v for k, v in os.environ.items() if not k.startswith(("RELAY_APK_", "RELAY_PARALLEL_"))}
    if password is not None:
        env["RELAY_SIGNING_PASS"] = password
    # Suppress subprocess diagnostics that might include personal paths or credentials.
    result = subprocess.run(list(map(str, args)), input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
    require(result.returncode == 0, Path(args[0]).name + " failed. Check tools, keystore, alias and authorizations.")
    return result.stdout


def cert(store, alias, password):
    return run("keytool", "-exportcert", "-keystore", store, "-storetype", "PKCS12",
               "-alias", alias, "-storepass:env", "RELAY_SIGNING_PASS", password=password)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def check_pin(channel, actual, pin):
    prod = (HERE / "apk-signer-sha256.txt").read_text().strip()
    require(re.fullmatch("[0-9a-f]{64}", actual), "Invalid certificate")
    if channel == "parallel":
        require(actual != prod, "Production signing keys cannot sign parallel APKs")
        require(actual == pin, "Parallel certificate mismatch or missing pin")
    else:
        require(channel == "production" and actual == prod, "Original release certificate required")


def external(path):
    path = path.expanduser().resolve()
    require(all(not (p / ".git").exists() for p in path.parents), "Keep the keystore outside Git")
    return path


def save_new(path, data):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    with path.open("xb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())


def backup(store, destination, alias, password, expected):
    dst = external(destination)
    require(not dst.with_suffix(".sha256").exists(), "Backup pin already exists")
    save_new(dst, store.read_bytes())
    require(digest(cert(dst, alias, password)) == expected, "Backup verification failed")
    save_new(dst.with_suffix(".sha256"), (expected + "\n").encode())


def provision(prefix, store, password, fingerprint):
    # No implicit replacement of existing keys. No credentials in argv, output, or workflow variables.
    opts = ("--repo", REPO)
    names = (prefix + "_KEYSTORE_B64", prefix + "_KEYSTORE_PASSWORD")
    existing = set(json.loads(run("gh", "secret", "list", *opts, "--json", "name", "--jq", "map(.name)")))
    require(not existing.intersection(names), "Existing GitHub secret detected. Refusing to replace it.")
    if prefix == "RELAY_PARALLEL":
        name = prefix + "_CERT_SHA256"
        variables = json.loads(run("gh", "variable", "list", *opts, "--json", "name,value"))
        pins = [item["value"] for item in variables if item["name"] == name]
        require(not pins or pins == [fingerprint], "Existing GitHub pin mismatch")
        if not pins:
            run("gh", "variable", "set", name, *opts, "--body", fingerprint)
    run("gh", "secret", "set", names[0], *opts, data=base64.b64encode(store.read_bytes()))
    run("gh", "secret", "set", names[1], *opts, data=password.encode())
    print("GitHub settings provisioned. Confirm by running the manual build.")


def sign(args, store, password, alias, pin, scratch):
    require(args.apk and args.out, "Specify --apk and a new --out directory")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    require(sdk, "Set ANDROID_HOME to an SDK with build-tools 35.0.0")
    bt = Path(sdk) / "build-tools" / "35.0.0"
    def tool(name):
        return bt / (name + (".exe" if os.name == "nt" else ""))
    signer = ("java", "-jar", bt / "lib" / "apksigner.jar")
    version = json.loads((HERE / "version.json").read_text())
    parallel = args.channel == "parallel"
    expected = PROD + (".parallel" if parallel else "")
    label = "Relay-ADB-Parallel.apk" if parallel else "Relay-ADB.apk"
    badging = run(tool("aapt2"), "dump", "badging", args.apk).decode("utf-8")
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging)
    require(package and package.groups() == (expected, str(version["versionCode"]), version["versionName"]),
            "Wrong application ID or version")
    require("application-debuggable" not in badging and "application-testOnly" not in badging, "Release APK required")
    manifest = run(tool("aapt2"), "dump", "xmltree", args.apk, "--file", "AndroidManifest.xml")
    require(b"android:testOnly" not in manifest, "Test-only build")
    require(b"qaFixtures" not in manifest and b"FixtureProvider" not in manifest, "QA build")
    aligned, signed = scratch / "aligned.apk", scratch / label
    run(tool("zipalign"), "-P", "16", "4", args.apk, aligned)
    run(*signer, "sign", "--ks", store, "--ks-type", "PKCS12", "--ks-key-alias", alias,
        "--ks-pass", "env:RELAY_SIGNING_PASS", "--v4-signing-enabled", "false", "--out", signed, aligned,
        password=password)
    report = run(*signer, "verify", "--verbose", "--print-certs", signed)
    certs = re.findall(rb"(?m)^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})\r?$", report)
    require(certs == [pin.encode()], "Unexpected APK certificate")
    run(tool("zipalign"), "-c", "-P", "16", "4", signed)
    sha = digest(signed.read_bytes())
    sha1 = re.search(rb"certificate SHA-1 digest: ([a-f0-9]{40})", report).group(1).decode()
    metadata = dict(applicationId=expected, versionCode=version["versionCode"], versionName=version["versionName"],
                    apkSha256=sha, certificateSha256=pin, certificateSha1=sha1, apkBytes=signed.stat().st_size)
    args.out.mkdir(parents=True, exist_ok=False)
    shutil.copyfile(signed, args.out / label)
    (args.out / "signature.txt").write_bytes(report)
    (args.out / "SHA256SUMS").write_bytes((sha + "  " + label + "\n").encode())
    (args.out / "build.json").write_text(json.dumps(metadata, indent=2) + "\n")
    print(expected, label, sha)


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["init", "check", "backup", "sign", "provision"])
    parser.add_argument("--channel", choices=["parallel", "production"], default="parallel")
    for arg in ("store", "backup", "apk", "out"):
        parser.add_argument("--" + arg, type=Path)
    parser.add_argument("--ci", action="store_true", help="Sign using provisioned Actions secrets")
    a = parser.parse_args()
    parallel = a.channel == "parallel"
    alias = "relay-parallel" if parallel else "relay"
    prefix = "RELAY_PARALLEL" if parallel else "RELAY_APK"
    with tempfile.TemporaryDirectory(prefix="relay-sign-") as tmp:
        scratch = Path(tmp)
        if a.ci:
            require(a.action == "sign" and not a.store, "CI can only sign")
            store = scratch / "ci.p12"
            encoded = os.environ.pop(prefix + "_KEYSTORE_B64", "")
            password = os.environ.pop(prefix + "_KEYSTORE_PASSWORD", "")
            require(encoded and password, "Persistent signing secrets missing")
            save_new(store, base64.b64decode(encoded, validate=True))
            pin = os.environ.get(prefix + "_CERT_SHA256", "")
        else:
            require(a.store and a.store.suffix.lower() == ".p12", "Set --store to a private .p12 path")
            store = external(a.store)
            pinfile = store.with_suffix(".sha256")
            if a.action == "init":
                require(parallel, "No production key generation")
                require(a.backup and not any(x.exists() for x in (store, pinfile, external(a.backup), external(a.backup).with_suffix(".sha256"))),
                        "A new store and a separate, new --backup are required")
                require(external(a.backup) != store and a.backup.suffix.lower() == ".p12", "Use distinct .p12 paths")
            else:
                require(store.is_file(), "Existing keystore required")
            require(sys.stdin.isatty(), "Use an interactive terminal for local signing")
            password = getpass.getpass("PKCS12 password (hidden): ")
            if a.action == "init":
                require(len(password) >= 20 and password.isascii() and password.isprintable() and password == password.strip(),
                        "Use a password manager and 20+ printable ASCII characters")
                require(password == getpass.getpass("Confirm password: "), "Passwords differ")
                temp = scratch / "new.p12"
                run("keytool", "-genkeypair", "-keystore", temp, "-storetype", "PKCS12", "-alias", alias,
                    "-storepass:env", "RELAY_SIGNING_PASS", "-keyalg", "RSA", "-keysize", "3072",
                    "-validity", "10950", "-dname", "CN=Relay ADB Parallel", "-noprompt", password=password)
                pin = digest(cert(temp, alias, password))
                save_new(store, temp.read_bytes())
                save_new(pinfile, (pin + "\n").encode())
            else:
                pin = pinfile.read_text().strip() if parallel else None
        public = cert(store, alias, password)
        actual = digest(public)
        check_pin(a.channel, actual, pin)
        print("Android OAuth SHA-1", hashlib.sha1(public).hexdigest().upper())
        print("Certificate SHA-256", actual)
        if a.action in ("backup", "init"):
            require(a.backup and a.backup.suffix.lower() == ".p12", "Provide --backup with a new .p12 path")
            backup(store, a.backup, alias, password, actual)
            print("Encrypted backup verified. Keep the password separately.")
        elif a.action == "sign":
            sign(a, store, password, alias, actual, scratch)
        elif a.action == "provision":
            require(input("Add signing secrets to " + REPO + "? Enter repository name: ") == REPO, "Cancelled")
            provision(prefix, store, password, actual)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, EOFError) as error:
        sys.exit(str(error) if isinstance(error, ValueError) else "Check paths, SDK, permissions and available tools.")
