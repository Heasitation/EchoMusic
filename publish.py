"""One-time historical release import. Only previously verified, signed public assets."""
import base64
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

repo = "Heasitation/EchoMusic"


def gh(*args):
    return subprocess.check_output(["gh", *args], text=True).strip()


def api(path):
    return json.loads(gh("api", "repos/" + repo + "/" + path))


def publish(record):
    tag = record["tag"]
    ref = api("git/ref/tags/" + tag)["object"]
    if ref["type"] != "tag" or api("git/tags/" + ref["sha"])["object"]["sha"] != record["commit"]:
        raise ValueError("Unexpected tag " + tag)
    data = base64.b64decode(api("git/blobs/" + record["blob"])["content"])
    digest = hashlib.sha256(data).hexdigest()
    if digest != record["sha"]:
        raise ValueError("APK hash mismatch for " + tag)
    releases = api("releases?per_page=100")
    release = next((r for r in releases if r["tag_name"] == tag), None)
    if release is not None and not release["draft"]:
        print("Already published", tag)
        return
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        apk = folder / record["file"]
        checksums = folder / "SHA256SUMS.txt"
        apk.write_bytes(data)
        checksums.write_text(f"{digest}  {apk.name}\n")
        if release is None:
            gh("release", "create", tag, "--repo", repo, "--draft", "--verify-tag",
               "--title", record["title"], "--notes", record["notes"])
            release = next(r for r in api("releases?per_page=100") if r["tag_name"] == tag)
        if (not release["draft"] or release["name"] != record["title"] or
                release["body"].strip() != record["notes"].strip()):
            raise ValueError("Unrecognized draft " + tag)
        files = {p.name: p for p in (apk, checksums)}
        existing = {a["name"] for a in release["assets"]}
        if not existing.issubset(files):
            raise ValueError("Unexpected asset " + tag)
        for name, path in files.items():
            if name not in existing:
                gh("release", "upload", tag, str(path), "--repo", repo)
        assets = api("releases/" + str(release["id"]))["assets"]
        if {a["name"] for a in assets} != set(files):
            raise ValueError("Missing asset " + tag)
        for asset in assets:
            expected = "sha256:" + hashlib.sha256(files[asset["name"]].read_bytes()).hexdigest()
            if asset["state"] != "uploaded" or asset["digest"] != expected:
                raise ValueError("Upload verification failed for " + tag)
        print(gh("release", "edit", tag, "--repo", repo, "--draft=false",
                 "--latest=" + ("true" if tag == "v0.7.2" else "false")), flush=True)


for entry in json.loads(Path("manifest.json").read_text()):
    publish(entry)
