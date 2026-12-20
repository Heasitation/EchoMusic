"""Stage a locally signed APK, or verify and deliver it from GitHub Actions."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

REPO = "Heasitation/EchoMusic"
CERT = "2fc3580fa0da119945ff15dbabec09ee5c2b3470055eb1df858a6e43d6bdb05a"
RECORD = Path(".github/signed-apk.json")
SDK = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
INPUTS = ["app", "gradle", "gradle.properties", "gradlew", "build.gradle", "settings.gradle", "build-native.sh"]


def run(*args, data=None):
    return subprocess.check_output(args, input=data).decode().strip()


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def source_id():
    tree = run("git", "ls-tree", "-r", "HEAD", "--", *INPUTS)
    return hashlib.sha256(tree.encode()).hexdigest()


def verify(path):
    info = run(SDK / "apksigner", "verify", "--verbose", "--print-certs", path)
    signers = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)", info)
    require(signers == [CERT], "Incorrect APK signer")
    run(SDK / "zipalign", "-c", "-P", "16", "4", path)
    badging = run(SDK / "aapt2", "dump", "badging", path)
    gradle = Path("app/build.gradle").read_text()
    version = re.search(r"versionName '([0-9.]+)'", gradle)[1]
    code = re.search(r"versionCode (\d+)", gradle)[1]
    package = f"name='app.echobay.music' versionCode='{code}' versionName='{version}'"
    require(package in badging.splitlines()[0] and "application-debuggable" not in badging
            and "application-label:'潮音'" in badging, "Wrong app, version or build type")
    print(package, "signature and alignment verified")
    return f"EchoMusic-{version}.apk"


def stage(path):
    require(not run("git", "status", "--porcelain", "--", *INPUTS), "Commit build inputs first")
    verify(path)
    raw = path.read_bytes()
    # Only the distributable APK is sent. No signing files or credentials are read.
    body = json.dumps({"encoding": "base64", "content": base64.b64encode(raw).decode()})
    blob = json.loads(run("gh", "api", f"repos/{REPO}/git/blobs", "--method", "POST",
                          "--input", "-", data=body.encode()))["sha"]
    record = dict(source=source_id(), blob=blob, sha256=hashlib.sha256(raw).hexdigest())
    RECORD.write_text(json.dumps(record, indent=2) + "\n")


def deliver():
    record = json.loads(RECORD.read_text())
    if record["source"] != source_id():
        require(os.getenv("GITHUB_EVENT_NAME") == "push", "This revision needs a new local signature")
        print("Source changed. Skipping the previous APK.")
        return
    blob = record["blob"]
    require(re.fullmatch("[0-9a-f]{40}", blob), "Invalid APK reference")
    response = json.loads(run("gh", "api", f"repos/{REPO}/git/blobs/{blob}"))
    raw = base64.b64decode(response["content"])
    digest = hashlib.sha256(raw).hexdigest()
    require(digest == record["sha256"], "APK digest mismatch")
    path = Path(os.environ["RUNNER_TEMP"]) / "signed.apk"
    path.write_bytes(raw)
    output_apk(path)


def output_apk(path):
    name = verify(path)
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    path = path.rename(path.with_name(name))
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"apk={path}", f"digest={digest}", sep="\n", file=output)


def sign():
    require(os.getenv("GITHUB_REPOSITORY") == REPO and os.getenv("GITHUB_REF") == "refs/heads/main"
            and os.getenv("GITHUB_EVENT_NAME") in ("push", "workflow_dispatch"), "Only sign on main")
    key = os.environ.pop("ANDROID_KEYSTORE_BASE64", "")
    password = os.environ.pop("ANDROID_STORE_PASSWORD", "")
    if not key and not password:
        require(not os.getenv("RELEASE_VERSION"), "Release requires android-signing secrets")
        print("::warning::Signing unavailable. Checking for a matching locally signed APK.")
        return deliver()
    require(key and password, "Incomplete android-signing configuration")
    unsigned = Path("app/build/outputs/apk/release/app-release-unsigned.apk")
    temp = Path(os.environ["RUNNER_TEMP"])
    path = temp / "signed.apk"
    with tempfile.TemporaryDirectory(dir=temp) as private:
        store = Path(private) / "original.p12"
        store.write_bytes(base64.b64decode(key, validate=True))
        aligned = Path(private) / "aligned.apk"
        run(SDK / "zipalign", "-P", "16", "4", unsigned, aligned)
        subprocess.run([SDK / "apksigner", "sign", "--ks", store, "--ks-pass", "stdin",
                        "--v4-signing-enabled", "false", "--out", path, aligned],
                       input=(password + "\n").encode(), check=True)
    output_apk(path)


if __name__ == "__main__":
    if sys.argv[1:] == ["deliver"]:
        deliver()
    elif sys.argv[1:] == ["sign"]:
        sign()
    elif len(sys.argv) == 3 and sys.argv[1] == "stage":
        stage(Path(sys.argv[2]))
    else:
        raise SystemExit("Use stage <signed.apk> or deliver or sign")
