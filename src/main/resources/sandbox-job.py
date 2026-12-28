import fcntl
import json
import os
from pathlib import Path
import selectors
import signal
import subprocess
import sys
import time

guest_id, job, action, milliseconds, expires = sys.argv[1:6]
directory = Path.home() / '.local' / 'state' / 'mnemosyne' / guest_id / job
limit = 64 * 1024
command_mask = os.umask(0o077)


def respond(status, exit_code=None):
    reply = dict(id=guest_id, job=job, status=status, exitCode=exit_code)
    if action in ('logs', 'result'):
        for name in ('stdout', 'stderr'):
            with (directory / name).open('rb') as output:
                data = output.read(limit + 1)
            reply[name] = data[:limit].decode('utf-8', 'replace')
            reply[name + 'Truncated'] = len(data) > limit
    print(json.dumps(reply))


def monitor(proc, deadline, logs):
    with selectors.DefaultSelector() as watch:
        for stream, log in zip((proc.stdout, proc.stderr), logs):
            watch.register(stream, selectors.EVENT_READ, log)
        while watch.get_map() or proc.poll() is None:
            left = deadline - time.monotonic()
            if left <= 0:
                return 'timed_out', None
            for key, _ in watch.select(min(left, 0.1)):
                data = os.read(key.fd, 65536)
                if not data:
                    watch.unregister(key.fileobj)
                else:
                    key.data.write(data[:limit + 1 - key.data.tell()])
        return 'finished', proc.returncode if proc.returncode >= 0 else 128 - proc.returncode


def execute(argv, deadline, logs):
    if deadline <= time.monotonic():
        return 'timed_out', None
    try:
        os.umask(command_mask)
        proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, start_new_session=True)
    except OSError as error:
        logs[1].write(str(error).encode()[:limit + 1])
        return 'finished', 127 if isinstance(error, FileNotFoundError) else 126
    finally:
        os.umask(0o077)
    try:
        return monitor(proc, deadline, logs)
    finally:
        if proc.returncode is None:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            proc.wait()


def deadline():
    return time.monotonic() + min(int(milliseconds) / 1000, int(expires) - time.time())


def start():
    end = deadline()
    directory.mkdir(parents=True)
    with (directory / 'lock').open('xb') as lock, \
            (directory / 'stdout').open('xb', buffering=0) as out, \
            (directory / 'stderr').open('xb', buffering=0) as err:
        # The worker inherits the locked file description. A crash releases it at once.
        fcntl.flock(lock, fcntl.LOCK_EX)
        if os.fork():
            respond('started')
            return
        os.setsid()
        with open(os.devnull, 'r+b') as null:
            for fd in (0, 1, 2):
                os.dup2(null.fileno(), fd)
        result = execute(sys.argv[6:], end, (out, err))
        temp = directory / 'result.tmp'
        temp.write_text(json.dumps(result))
        temp.rename(directory / 'result')


def inspect():
    try:
        lock = (directory / 'lock').open('rb')
    except FileNotFoundError:
        sys.exit(3)
    with lock:
        end = deadline()
        while True:
            try:
                fcntl.flock(lock, fcntl.LOCK_SH | fcntl.LOCK_NB)
                break
            except BlockingIOError:
                if action != 'result':
                    respond('running')
                    return
                left = end - time.monotonic()
                if left <= 0:
                    sys.exit(4)
                time.sleep(min(left, 0.1))
        result = directory / 'result'
        if result.is_file():
            respond(*json.loads(result.read_text()))
        else:
            respond('interrupted')


if action == 'start':
    start()
else:
    inspect()
