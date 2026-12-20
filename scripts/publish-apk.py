"""Publish the exact verified artifact from an explicitly requested main run."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

REPO = "Heasitation/EchoMusic"
VERSION = r"(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)"


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def api(path, **fields):
    args = ["gh", "api", f"repos/{REPO}/{path}"]
    for name, value in fields.items():
        args.extend(["-f", f"{name}={value}"])
    return json.loads(subprocess.check_output(args))


def check_version(version, gradle):
    require(re.fullmatch(VERSION, version), "Expected a version like 0.7.6")
    require(f"versionName '{version}'" in gradle, "Version must match app/build.gradle")
    return int(re.search(r"versionCode (\d+)", gradle)[1])


def publish():
    env = os.environ
    require(env["GITHUB_REPOSITORY"] == REPO and env["GITHUB_REF"] == "refs/heads/main"
            and env["GITHUB_EVENT_NAME"] == "workflow_dispatch", "Manual main runs only")
    version = env["RELEASE_VERSION"]
    notes = env["RELEASE_NOTES"].strip()
    require(notes, "Release notes required")
    code = check_version(version, Path("app/build.gradle").read_text())
    sha = env["GITHUB_SHA"]
    require(api("git/ref/heads/main")["object"]["sha"] == sha, "Main has changed, run again")
    apk = Path("dist") / f"EchoMusic-{version}.apk"
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    require(digest == env["APK_SHA256"], "Artifact digest mismatch")

    def parts(v):
        return tuple(map(int, v.split(".")))

    refs = api("git/matching-refs/tags/v")
    versions = [r["ref"].removeprefix("refs/tags/v") for r in refs
                if re.fullmatch("refs/tags/v" + VERSION, r["ref"])]
    if versions:
        previous = max(versions, key=parts)
        require(parts(version) > parts(previous), "Version must be newer than existing tags")
        previous_gradle = subprocess.check_output(
            ["git", "show", f"refs/tags/v{previous}:app/build.gradle"], text=True)
        require(code > check_version(previous, previous_gradle), "Increase versionCode")
    tag = "v" + version
    checksum = apk.with_name("SHA256SUMS.txt")
    checksum.write_text(f"{digest}  {apk.name}\n")
    title = f"潮音 {tag}"
    obj = api("git/tags", tag=tag, message=title, object=sha, type="commit")
    # POST only. Never move a tag or replace an existing release.
    api("git/refs", ref="refs/tags/" + tag, sha=obj["sha"])
    subprocess.run(["gh", "release", "create", tag, str(apk), str(checksum),
                    "--repo", REPO, "--verify-tag", "--title", title, "--notes-file", "-"],
                   input=notes, text=True, check=True)
    release = api("releases/tags/" + tag)
    assets = {a["name"]: a["digest"] for a in release["assets"]}
    for path in (apk, checksum):
        require(assets.get(path.name) == "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest(),
                "Remote asset digest mismatch")
    print(release["html_url"])


if __name__ == "__main__":
    publish()
