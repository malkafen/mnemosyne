import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile


def ensure_directory(directory):
    path = Path("/")
    for part in directory.parts[1:]:
        path /= part
        if path.is_symlink():
            sys.exit("Sync refuses destination symlinks")
        path.mkdir(mode=0o700, exist_ok=True)


def changed(target, info):
    if target.is_symlink() or (target.exists() and not target.is_file()):
        sys.exit("Sync expects regular destination files")
    if not target.exists() or target.stat().st_size != info["size"]:
        return True
    if bool(target.stat().st_mode & 0o100) != info["executable"]:
        return True
    digest = hashlib.sha256()
    with target.open("rb") as file:
        for block in iter(lambda: file.read(65536), b""):
            digest.update(block)
    return digest.hexdigest() != info["digest"]


def receive_content(temp, info, digest):
    remaining = info["size"]
    while remaining:
        block = sys.stdin.buffer.read(min(65536, remaining))
        if not block:
            sys.exit("Incomplete sync transfer")
        temp.write(block)
        digest.update(block)
        remaining -= len(block)
    if digest.hexdigest() != info["digest"]:
        sys.exit("SOURCE changed during sync")


def receive(target, info):
    digest = hashlib.sha256()
    temp = tempfile.NamedTemporaryFile(dir=target.parent, delete=False)
    try:
        with temp:
            receive_content(temp, info, digest)
            if info["executable"]:
                os.fchmod(temp.fileno(), 0o700)
        os.replace(temp.name, target)
    finally:
        if os.path.exists(temp.name):
            os.unlink(temp.name)


def sync(root):
    ensure_directory(root)
    needed = []
    response = bytearray()
    for info in json.loads(sys.stdin.buffer.readline()):
        target = root / info["path"]
        ensure_directory(target.parent)
        if changed(target, info):
            needed.append((target, info))
            response.extend(b"1")
        else:
            response.extend(b"0")
    sys.stdout.buffer.write(response + b"\n")
    sys.stdout.buffer.flush()
    for target, info in needed:
        receive(target, info)


try:
    sync(Path(sys.argv[1]))
except OSError as error:
    sys.exit(f"Sync failed: {error}")
