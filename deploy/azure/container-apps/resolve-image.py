#!/usr/bin/env python3
"""Resolve the venue image and its matching covia-sql module (covia#752).

Prints one line: <image@digest> <commit> <module-url> <module-sha256>.

The image is the published ghcr.io venue image, named by tag or by digest; its
commit is its org.opencontainers.image.revision label. The module must come
from a release built from that same commit, since a module matches the venue
it loads into. With --wait, a release still pointing at an older commit is
polled until it catches up: the qa snapshot release and the image are
published side by side.

Usage: resolve-image.py <repo> <tag|sha256:digest> <release> [--wait SECONDS]
"""
import json
import sys
import time
import urllib.request

ACCEPT = ",".join([
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
])


def get(url, headers=None):
    return urllib.request.urlopen(urllib.request.Request(url, headers=headers or {}), timeout=30)


def image(repo, ref):
    token = json.load(get(f"https://ghcr.io/token?scope=repository:{repo}:pull"))["token"]
    auth = {"Authorization": f"Bearer {token}"}
    r = get(f"https://ghcr.io/v2/{repo}/manifests/{ref}", {**auth, "Accept": ACCEPT})
    digest = r.headers["Docker-Content-Digest"]
    manifest = json.load(r)
    if "manifests" in manifest:  # an index: take the linux/amd64 image
        entry = next(m for m in manifest["manifests"]
                     if m.get("platform", {}).get("architecture") == "amd64")
        manifest = json.load(get(f"https://ghcr.io/v2/{repo}/manifests/{entry['digest']}",
                                 {**auth, "Accept": ACCEPT}))
    config = json.load(get(f"https://ghcr.io/v2/{repo}/blobs/{manifest['config']['digest']}", auth))
    return f"ghcr.io/{repo}@{digest}", config["config"]["Labels"]["org.opencontainers.image.revision"]


def module(repo, release, commit, wait):
    deadline = time.time() + wait
    while True:
        rel = json.load(get(f"https://api.github.com/repos/{repo}/releases/tags/{release}"))
        if rel["target_commitish"] == commit:
            break
        if time.time() >= deadline:
            sys.exit(f"Release {release} was built from {rel['target_commitish']}, the image from "
                     f"{commit}: use the release matching the image")
        print(f"Waiting for release {release} to reach {commit[:12]}...", file=sys.stderr)
        time.sleep(30)
    jar = next(a for a in rel["assets"]
               if a["name"].startswith("covia-sql-") and a["name"].endswith("-module.jar"))
    sha = next(a for a in rel["assets"] if a["name"] == jar["name"] + ".sha256")
    return jar["browser_download_url"], get(sha["browser_download_url"]).read().decode().split()[0]


def main(argv):
    if len(argv) not in (3, 5) or (len(argv) == 5 and argv[3] != "--wait"):
        sys.exit(__doc__)
    repo, ref, release = argv[:3]
    wait = int(argv[4]) if len(argv) == 5 else 0
    ref_image, commit = image(repo, ref)
    url, sha256 = module(repo, release, commit, wait)
    print(ref_image, commit, url, sha256)


if __name__ == "__main__":
    main(sys.argv[1:])
