#!/usr/bin/env python3
"""Pack a provider directory into a .bit-extension file.

The package is a plain ZIP holding manifest.json plus the .lua sources
(readable with java.util.zip on every runtime, no native code needed).
The manifest's `files` map is (re)computed here as lowercase hex SHA-256
over every payload file except manifest.json itself, then verified by
reopening the finished artifact.
"""
import hashlib
import io
import json
import sys
import zipfile
from pathlib import Path


def fail(msg):
    print(f"pack: error: {msg}", file=sys.stderr)
    sys.exit(1)


def main():
    if len(sys.argv) != 3:
        fail("usage: pack.py <provider-dir> <output.bit-extension>")
    src = Path(sys.argv[1])
    out = Path(sys.argv[2])
    manifest_path = src / "manifest.json"
    if not manifest_path.is_file():
        fail(f"no manifest.json in {src}")
    manifest = json.loads(manifest_path.read_text())
    if manifest.get("format") != 1 or not manifest.get("id") or not manifest.get("entry"):
        fail("manifest needs format=1, an id and an entry module")
    lua_files = sorted(p for p in src.glob("*.lua") if p.is_file())
    if manifest["entry"] not in [p.name for p in lua_files]:
        fail(f"entry module {manifest['entry']} not in {src}")
    files = {}
    for p in lua_files:
        files[p.name] = hashlib.sha256(p.read_bytes()).hexdigest()
    manifest["files"] = files

    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        zf.writestr("manifest.json", json.dumps(manifest, indent=2) + "\n")
        for p in lua_files:
            zf.writestr(p.name, p.read_bytes())
    raw = buf.getvalue()
    if raw[:4] != b"PK\x03\x04":
        fail("produced file lacks the ZIP magic")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(raw)

    # Verify: reopen, rehash every payload file.
    with zipfile.ZipFile(io.BytesIO(raw)) as zf:
        names = zf.namelist()
        if "manifest.json" not in names or manifest["entry"] not in names:
            fail("produced package is missing manifest/entry")
        for name, want in files.items():
            if hashlib.sha256(zf.read(name)).hexdigest() != want:
                fail(f"verify mismatch for {name}")
    print(f"pack: {out} ({len(raw)} bytes, sha256 {hashlib.sha256(raw).hexdigest()})")


if __name__ == "__main__":
    main()
