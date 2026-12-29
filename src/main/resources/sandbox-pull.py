import os
import stat
import struct
import sys
from pathlib import Path

root = Path(sys.argv[1])
out = sys.stdout.buffer
workspace = sys.argv[2] == "patch"


def send(path, recursive=True):
    mode = path.lstat().st_mode
    name = str(path.relative_to(root)).encode('utf-8')
    if stat.S_ISDIR(mode):
        out.write(struct.pack('>Hq', len(name), -1) + name)
        if not recursive:
            return
        for child in path.iterdir():
            if not workspace or child.name.lower() != ".git":
                send(child)
    elif stat.S_ISREG(mode):
        send_file(path, name, mode)
    else:
        sys.exit('Pull only regular files and directories without symlinks')


def send_file(path, name, mode):
    with open(path, 'rb', opener=lambda p, flags: os.open(p, flags | os.O_NOFOLLOW)) as f:
        left = os.fstat(f.fileno()).st_size
        out.write(struct.pack('>Hq', len(name), left) + name)
        if workspace:
            out.write(struct.pack("?", bool(mode & stat.S_IXUSR)))
        while left:
            block = f.read(min(left, 65536))
            if not block:
                sys.exit('File changed while downloading')
            out.write(block)
            left -= len(block)


def select_artifacts(patterns):
    selected = set()
    for pattern in patterns:
        relative = Path(pattern)
        if relative.is_absolute() or '..' in relative.parts or not relative.name:
            sys.exit('Invalid artifact path')
        parent = root / relative.parent
        if parent.is_symlink() or any(p.is_symlink() for p in parent.parents):
            sys.exit('Artifact path contains a symlink')
        matches = list(parent.glob(relative.name))
        if not matches:
            print('No artifact matched ' + pattern, file=sys.stderr)
        selected.update(matches)
    return selected


def artifacts(patterns):
    if root.is_symlink() or not root.is_dir():
        sys.exit('Invalid task workspace')
    send(root, recursive=False)
    sent = {root}
    selected = select_artifacts(patterns)
    for path in sorted(selected):
        if any(p in selected for p in path.parents):
            continue
        for ancestor in reversed(path.relative_to(root).parents):
            directory = root / ancestor
            if directory not in sent:
                send(directory, recursive=False)
                sent.add(directory)
        send(path)


if any(p.is_symlink() for p in root.parents):
    sys.exit('Use a guest path without symlinks')
try:
    if len(sys.argv) > 3:
        artifacts(sys.argv[3:])
    else:
        send(root)
    out.write(bytes(2))
except OSError as error:
    sys.exit(str(error))
