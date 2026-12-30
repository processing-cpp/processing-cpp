#!/usr/bin/env python3
"""
Creates a clean, distributable .zip of the CppMode folder for a release.

All CI workflows are triggered and waited on in parallel using threads.
Artifacts are also downloaded in parallel once their runs complete.

Usage:
    create-release.py [version]

If no version is given, the zip is named CppMode.zip; otherwise it's
named CppMode-<version>.zip (e.g. CppMode-0.2.0.zip).
"""

import os
import re
import sys
import json
import time
import shutil
import zipfile
import tempfile
import subprocess
import threading
import datetime
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor, as_completed

REPO         = os.environ.get("GITHUB_REPOSITORY") or "processing-cpp/processing-cpp"
CPPMODE_DIR  = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUTPUT_DIR   = os.path.dirname(CPPMODE_DIR)

# ── Helpers ────────────────────────────────────────────────────────────────────

_print_lock = threading.Lock()

def log(msg):
    with _print_lock:
        print(msg, flush=True)

def gh(*args, **kwargs):
    return subprocess.run(
        ["gh"] + list(args),
        capture_output=True, text=True, **kwargs
    )

# ── Version bump ───────────────────────────────────────────────────────────────

def release_number(tag):
    """version=: one more than the latest published release's (the number the
    Contribution Manager compares). The same tag built again keeps its number;
    with no release to read, one more than the file's."""
    latest = gh("release", "view", "--repo", REPO, "--json", "tagName", "-q", ".tagName").stdout.strip()
    txt = gh("release", "download", "--repo", REPO, "--pattern", "CppMode.txt", "--output", "-").stdout
    m = re.search(r"^version=(\d+)", txt, re.M)
    if m:
        prev = int(m.group(1))
        return prev if latest in (tag, "v" + tag.lstrip("v")) else prev + 1
    here = open(os.path.join(CPPMODE_DIR, "mode.properties")).read()
    m = re.search(r"^version=(\d+)", here, re.M)
    return (int(m.group(1)) if m else 0) + 1

def bump_version_files(tag):
    number = release_number(tag)
    log(f"version {tag.lstrip('v')}, number {number}")
    targets = [
        (os.path.join(CPPMODE_DIR, "mode.properties"), "prettyVersion"),
        (os.path.join(CPPMODE_DIR, "CppMode.txt"),      "prettyVersion"),
    ]
    for path, pretty_key in targets:
        if not os.path.exists(path):
            log(f"WARNING: {path} not found, skipping.")
            continue
        lines = open(path).readlines()
        new_lines = []
        for line in lines:
            if line.startswith("version="):
                new_lines.append(f"version={number}\n")
            elif line.startswith(pretty_key + "="):
                new_lines.append(f"{pretty_key}={tag.lstrip('v')}\n")
            else:
                new_lines.append(line)
        with open(path, "w") as f:
            f.writelines(new_lines)
        log(f"Updated {os.path.basename(path)}: {pretty_key}={tag}, version bumped")

# ── CI trigger + wait (one workflow) ──────────────────────────────────────────

def trigger_workflow(workflow_file):
    """Trigger a workflow_dispatch run and return its run ID, or None on failure."""
    trigger_time = time.time()
    r = gh("workflow", "run", workflow_file, "--repo", REPO)
    if r.returncode != 0:
        log(f"  [{workflow_file}] trigger FAILED: {r.stderr.strip()}")
        return None
    # Poll until we see a run whose createdAt is >= our trigger time (up to 60s)
    for _ in range(12):
        time.sleep(5)
        r2 = gh("run", "list", "--repo", REPO, "--workflow", workflow_file,
                 "--limit", "5", "--json", "databaseId,createdAt")
        if r2.returncode != 0 or not r2.stdout.strip():
            continue
        for run in json.loads(r2.stdout):
            created = datetime.datetime.fromisoformat(
                run["createdAt"].replace("Z", "+00:00")).timestamp()
            if created >= trigger_time - 10:   # 10s buffer for clock skew
                log(f"  [{workflow_file}] triggered → run {run['databaseId']}")
                return run["databaseId"]
    log(f"  [{workflow_file}] could not find new run after trigger")
    return None

def wait_for_run(workflow_file, run_id):
    """Poll until the run completes. Returns True on success."""
    while True:
        r = gh("run", "view", str(run_id), "--repo", REPO,
               "--json", "status,conclusion")
        if r.returncode != 0:
            time.sleep(15)
            continue
        data = json.loads(r.stdout)
        if data["status"] == "completed":
            ok = data["conclusion"] == "success"
            log(f"  [{workflow_file}] run {run_id} → {data['conclusion']}")
            return ok
        log(f"  [{workflow_file}] run {run_id}: {data['status']}… waiting 15s")
        time.sleep(15)

def trigger_and_wait(workflow_file):
    """Trigger a workflow and wait for it. Returns (workflow_file, run_id|None).
    One job failing doesn't take away what the others made: the run counts
    either way, so that all that's missing is reported at once."""
    run_id = trigger_workflow(workflow_file)
    if run_id is not None:
        wait_for_run(workflow_file, run_id)
    return workflow_file, run_id

# ── Artifact downloads ─────────────────────────────────────────────────────────

def download_artifact(run_id, artifact_name, dest_dir, flatten=False):
    """Download a single artifact from a run into dest_dir."""
    dest_dir = Path(dest_dir)
    dest_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        r = gh("run", "download", str(run_id), "--repo", REPO,
               "--name", artifact_name, "--dir", tmp)
        if r.returncode != 0:
            # shows on the run's page on GitHub, not only in the log
            log(f"::error::{artifact_name} is missing: {r.stderr.strip()[:120]}")
            return False
        for f in Path(tmp).rglob("*"):
            if f.is_file():
                shutil.copy2(f, dest_dir / f.name)
        files = [f.name for f in dest_dir.iterdir() if f.is_file()]
        log(f"  {artifact_name}: {files}")
    return True

def download_all_artifacts(run_ids):
    """Download all artifacts from completed runs in parallel."""
    root  = Path(CPPMODE_DIR)
    tasks = []

    cache_run = run_ids.get("build-cache.yml")
    if cache_run:
        for platform in ["linux-x64", "windows-x64", "macos-arm64", "macos-x64"]:
            dest = root / "cache" / platform
            if dest.exists():
                shutil.rmtree(dest)
            tasks.append((cache_run, f"cache-{platform}", dest, False))
            # the same for the libprocessing renderer (cache/<platform>-libprocessing)
            lp_dest = root / "cache" / f"{platform}-libprocessing"
            if lp_dest.exists():
                shutil.rmtree(lp_dest)
            tasks.append((cache_run, f"cache-{platform}-libprocessing", lp_dest, False))
        # Windows runtime DLLs also live in build-cache artifacts
        tasks.append((cache_run, "windows-runtime-dlls",
                      root / "libs" / "windows-x64", False))

    ts_run = run_ids.get("build-linux-ts-native.yml")
    if ts_run:
        # Download artifact to a staging dir, then distribute files to their destinations
        tasks.append((ts_run, "linux-ts-native",
                      root / "_linux_ts_staging", False))

    log(f"\nDownloading {len(tasks)} artifact(s) in parallel…")
    with ThreadPoolExecutor(max_workers=max(len(tasks), 1)) as ex:
        futures = [ex.submit(download_artifact, *t) for t in tasks]
        done = [f.result() for f in futures]
    # A missing piece is usually code that doesn't compile on that platform, and
    # then it doesn't compile on people's computers either. If GitHub just had
    # no machine free, run the release job again.
    if len(tasks) < 10 or not all(done):
        log("  ERROR: the release isn't complete; not building the zips"); sys.exit(1)

    # Distribute linux-ts-native staging files to their final destinations
    staging = root / "_linux_ts_staging"
    if staging.exists():
        so = staging / "libjava-tree-sitter.so"
        jar = staging / "java-tree-sitter-1.9.1.jar"
        if so.exists():
            dest = root / "libs" / "linux-x64"
            dest.mkdir(parents=True, exist_ok=True)
            shutil.copy2(so, dest / so.name)
            log(f"  linux-x64: ['{so.name}']")
        if jar.exists():
            shutil.copy2(jar, root / "mode" / jar.name)
            log(f"  mode: ['{jar.name}'] (patched with glibc .so)")
        shutil.rmtree(staging)

# ── Zip assembly ───────────────────────────────────────────────────────────────

# local working files that never belong in a release
LOCAL_ONLY_DIRS = {".bak", "__pycache__", "_linux_ts_staging"}

def should_prune_dir(path):
    rel   = os.path.relpath(path, CPPMODE_DIR)
    parts = rel.split(os.sep)
    if len(parts) >= 1 and parts[0] in (".git", ".github"): return True
    # cache/<platform>-libprocessing ships now: CI builds it for every platform, and
    # download_all_artifacts replaces whatever was built locally before zipping
    if parts[0] == "cache" and parts[-1].startswith("pch-"): return True
    return parts[-1] in LOCAL_ONLY_DIRS

def should_skip_file(path):
    rel   = os.path.relpath(path, CPPMODE_DIR)
    parts = rel.split(os.sep)
    if len(parts) >= 1 and parts[0] in (".git", ".github"): return True
    name = parts[-1]
    # a precompiled header only works with the exact g++ that made it, so everyone's
    # is made on their own computer (CppPch.java); shipping four was 114 MB for nothing
    return name.startswith("hs_err_pid") or name.endswith((".pyc", ".gch")) or name in (".DS_Store", "source.txt")

def build_zip(version):
    base = "CppMode"
    zip_name = f"{base}.zip"  # stable name; the version is in mode.properties and CppMode.txt
    zip_path = os.path.join(OUTPUT_DIR, zip_name)
    if os.path.exists(zip_path):
        os.remove(zip_path)

    included = skipped = 0
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
        for root, dirs, files in os.walk(CPPMODE_DIR):
            dirs[:] = [d for d in dirs
                       if not should_prune_dir(os.path.join(root, d))]
            rel_dir = os.path.relpath(root, CPPMODE_DIR)
            kept_any = any(
                not should_skip_file(os.path.join(root, f)) for f in files)
            if not kept_any:
                zf.write(root, os.path.join("CppMode", rel_dir) + "/")
            for fname in files:
                full = os.path.join(root, fname)
                if should_skip_file(full):
                    skipped += 1
                    continue
                arcname = os.path.join(
                    "CppMode", os.path.relpath(full, CPPMODE_DIR))
                zf.write(full, arcname)
                included += 1

    size_mb = os.path.getsize(zip_path) / (1024 * 1024)
    log(f"\nCreated {zip_path} ({size_mb:.2f} MB)")
    log(f"  {included} files included, {skipped} skipped")

# ── Publish ────────────────────────────────────────────────────────────────────

def publish(version):
    """Puts CppMode.zip and CppMode.txt on the v<version> release. The
    Contribution Manager reads releases/latest/download/CppMode.txt and
    installs the CppMode.zip next to it."""
    tag = version if version.startswith("v") else f"v{version}"
    files = [os.path.join(OUTPUT_DIR, "CppMode.zip"), os.path.join(CPPMODE_DIR, "CppMode.txt")]
    if gh("release", "view", tag, "--repo", REPO).returncode == 0:
        r = gh("release", "upload", tag, *files, "--repo", REPO, "--clobber")
    else:
        r = gh("release", "create", tag, *files, "--repo", REPO,
               "--title", f"C++ Mode {tag.lstrip('v')}", "--generate-notes")
    if r.returncode != 0:
        log(f"\nCouldn't publish {tag}: {r.stderr.strip()}")
        sys.exit(1)
    log(f"\nPublished {tag}: CppMode.zip, CppMode.txt")

# ── Main ───────────────────────────────────────────────────────────────────────

# The libprocessing renderer's C library comes from this release of the fork
# (llamasjc/libprocessing). Bump it when you tag a new fork release.
LIBPROCESSING_TAG = "v0.0.8-fork.3"

WORKFLOWS = [
    "build-cache.yml",            # → cache/linux-x64, windows-x64, macos-*/
                                  #   + libs/windows-x64 runtime DLLs
    "build-linux-ts-native.yml",  # → libs/linux-x64/libjava-tree-sitter.so
]

def main():
    version = sys.argv[1] if len(sys.argv) > 1 else None
    if version:
        bump_version_files(version)

    log(f"\nTriggering {len(WORKFLOWS)} CI workflow(s) in parallel…")
    run_ids = {}
    with ThreadPoolExecutor(max_workers=len(WORKFLOWS)) as ex:
        futures = {ex.submit(trigger_and_wait, wf): wf for wf in WORKFLOWS}
        for f in as_completed(futures):
            wf, run_id = f.result()
            run_ids[wf] = run_id
            if run_id is None:
                log(f"  WARNING: {wf} couldn't be started; its artifacts will be missing")

    download_all_artifacts(run_ids)

    log(f"\nFetching the libprocessing renderer ({LIBPROCESSING_TAG})...")
    fetch = subprocess.run([sys.executable, os.path.join(CPPMODE_DIR, "scripts", "fetch-libprocessing.py"),
                            LIBPROCESSING_TAG])
    if fetch.returncode != 0:
        log("  ERROR: couldn't fetch libprocessing; not building the release zips"); sys.exit(1)
    # fetch-libprocessing.py passes over what the engine's release doesn't have
    for plat, lib in (("linux-x64", "libprocessing.so"), ("macos-arm64", "libprocessing.dylib"),
                      ("windows-x64", "processing.dll")):
        if not os.path.isfile(os.path.join(CPPMODE_DIR, "libs", plat, "libprocessing", lib)):
            log(f"  ERROR: no {lib} for {plat}. Is libprocessing {LIBPROCESSING_TAG} released, with that platform?")
            sys.exit(1)

    build_zip(version)  # CppMode.zip: everything, including the libprocessing renderer
    if version and "--publish" in sys.argv:
        publish(version)

if __name__ == "__main__":
    main()
