#!/usr/bin/env python3
"""Copy language packs from the upstream CDN into a GitHub release of this repository
and write a catalog index that points to the copies.

Mirrored: translation, dictionaries, OCR and support packs (all unchanged), plus two
text-to-speech voices that were checked for licensing (Kokoro English, Piper ru_RU denis).
Everything else keeps its original URL.

Run by the "Mirror language packs" workflow. Set DRY_RUN=1 to only print what would happen.
Re-running is safe: files that are already in the release are skipped.
"""
import copy
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request

REPO = os.environ.get("GITHUB_REPOSITORY", "1Vyacheslav11/offline-translator")
TAG = os.environ.get("MIRROR_TAG", "language-packs-1")
DRY_RUN = os.environ.get("DRY_RUN") == "1"
SRC_INDEX = "app/src/main/assets/index_v7.json"
OUT_INDEX = "index_v7.json"

# Voice packs we are allowed to mirror (licensing checked, see THIRD_PARTY_NOTICES.md).
KEEP_TTS = {
    "tts-kokoro_mnn-en-us-af-heart-kokoro-mnn-v1.0",
    "tts-kokoro_mnn-en-gb-bf-emma-kokoro-mnn-v1.0",
    "tts-piper-ru-ru-denis-medium",
}


def wanted(pack_id, pack):
    return pack["feature"] != "tts" or pack_id in KEEP_TTS


def asset_name(url):
    base = os.path.basename(urllib.parse.urlparse(url).path)
    base = re.sub(r"[^A-Za-z0-9._-]", "_", base)
    return hashlib.sha1(url.encode()).hexdigest()[:10] + "_" + base


def run(cmd, **kw):
    return subprocess.run(cmd, check=True, text=True, **kw)


def existing_assets():
    """Names of files already in the release, or None if the release does not exist yet."""
    rel = subprocess.run(
        ["gh", "api", f"repos/{REPO}/releases/tags/{TAG}", "--jq", ".id"],
        capture_output=True, text=True,
    )
    if rel.returncode != 0:
        return None
    out = subprocess.run(
        ["gh", "api", "--paginate", f"repos/{REPO}/releases/{rel.stdout.strip()}/assets", "--jq", ".[].name"],
        capture_output=True, text=True, check=True,
    )
    return set(out.stdout.split())


def download(url, path):
    req = urllib.request.Request(url, headers={"User-Agent": "reoro-mirror/1.0"})
    with urllib.request.urlopen(req, timeout=120) as resp, open(path, "wb") as f:
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            f.write(chunk)
    if os.path.getsize(path) == 0:
        raise IOError("empty download")


def with_retries(fn, what, tries=4):
    for attempt in range(1, tries + 1):
        try:
            return fn()
        except Exception as e:  # noqa: BLE001
            print(f"  {what} failed ({attempt}/{tries}): {e}", flush=True)
            if attempt == tries:
                raise
            time.sleep(5 * attempt)


def main():
    index = json.load(open(SRC_INDEX, encoding="utf-8"))
    packs = index["packs"]

    mapping = {}  # original url -> asset name
    for pack_id, pack in packs.items():
        if not wanted(pack_id, pack):
            continue
        for f in pack["files"]:
            mapping.setdefault(f["url"], asset_name(f["url"]))

    names = list(mapping.values())
    assert len(names) == len(set(names)), "asset names are not unique"
    print(f"{len(mapping)} files to mirror into release {TAG} of {REPO}", flush=True)

    if not DRY_RUN:
        have = existing_assets()
        if have is None:
            run(["gh", "release", "create", TAG, "--repo", REPO, "--prerelease",
                 "--title", "Language packs (mirror)",
                 "--notes", "Unmodified copies of language packs from the upstream Offline Translator CDN."])
            have = set()
        todo = [(u, n) for u, n in mapping.items() if n not in have]
        print(f"{len(have)} already uploaded, {len(todo)} to go", flush=True)
        with tempfile.TemporaryDirectory() as tmp:
            for i, (url, name) in enumerate(todo, 1):
                path = os.path.join(tmp, name)
                with_retries(lambda: download(url, path), f"download {name}")
                with_retries(lambda: run(["gh", "release", "upload", TAG, path, "--repo", REPO, "--clobber"]),
                             f"upload {name}")
                os.remove(path)
                if i % 20 == 0:
                    print(f"  {i}/{len(todo)}", flush=True)
                time.sleep(0.3)

    base = f"https://github.com/{REPO}/releases/download/{TAG}/"
    out = copy.deepcopy(index)
    for pack_id, pack in out["packs"].items():
        if wanted(pack_id, pack):
            for f in pack["files"]:
                f["url"] = base + mapping[f["url"]]

    with open(OUT_INDEX, "w", encoding="utf-8") as fh:
        json.dump(out, fh, ensure_ascii=False, indent=2)
    print(f"wrote {OUT_INDEX}", flush=True)

    if not DRY_RUN:
        run(["gh", "release", "upload", TAG, OUT_INDEX, "--repo", REPO, "--clobber"])
        print("index URL:", base + OUT_INDEX, flush=True)


if __name__ == "__main__":
    sys.exit(main())
