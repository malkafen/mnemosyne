import os
import stat
import struct
import sys
from pathlib import Path

root = Path(sys.argv[1])
out = sys.stdout.buffer
workspace = sys.argv[2] == "patch"


def send(path):
    mode = path.lstat().st_mode
    name = str(path.relative_to(root)).encode('utf-8')
    if stat.S_ISDIR(mode):
        out.write(struct.pack('>Hq', len(name), -1) + name)
        for child in path.iterdir():
            if not workspace or child.name.lower() != ".git":
                send(child)
    elif stat.S_ISREG(mode):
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
    else:
        sys.exit('Pull only regular files and directories without symlinks')


if any(p.is_symlink() for p in root.parents):
    sys.exit('Use a guest path without symlinks')
try:
    send(root)
    out.write(bytes(2))
except OSError as error:
    sys.exit(str(error))
