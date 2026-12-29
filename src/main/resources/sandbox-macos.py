import fcntl
import json
import os
import platform
import re
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time
import uuid
from contextlib import contextmanager
from pathlib import Path
from typing import NamedTuple


class QemuTools(NamedTuple):
    binary: Path
    img: Path
    share: Path
    accel: str


def require(condition, message):
    if not condition:
        raise ValueError(message)


def run(*args, cwd=None):
    result = subprocess.run(args, cwd=cwd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, timeout=25, text=True)
    require(result.returncode == 0, Path(args[0]).name + " failed: " + result.stderr.strip()[:300])
    return result.stdout.strip()


def tools(mac):
    arch = mac["architecture"]
    prefix = mac["qemuPrefix"]
    if not prefix:
        prefix = "/opt/homebrew" if Path("/opt/homebrew/bin/qemu-img").exists() else "/usr/local"
    binary = Path(prefix) / "bin" / ("qemu-system-" + arch)
    img = binary.with_name("qemu-img")
    share = Path(prefix) / "share/qemu"
    for tool in (binary, img, "/usr/bin/nc", "/usr/bin/hdiutil"):
        require(os.access(tool, os.X_OK), "Missing executable " + str(tool))
    if arch == "aarch64":
        require((share / "edk2-aarch64-code.fd").is_file(), "Missing QEMU arm64 UEFI firmware")
    native = {"arm64": "aarch64", "x86_64": "x86_64"}.get(platform.machine())
    hvf = arch == native and run("/usr/sbin/sysctl", "-n", "kern.hv_support") == "1"
    accel = mac["acceleration"]
    if accel == "auto":
        accel = "hvf" if hvf else "tcg"
    require(accel != "hvf" or hvf, "HVF unavailable for this guest. Use macos.acceleration: tcg")
    require(accel in run(binary, "-accel", "help").split(), "QEMU lacks " + accel)
    return QemuTools(binary, img, share, accel)


def base_image(root, img, name, disk):
    base = root / name
    require(base.parent == root and not base.is_symlink() and base.is_file(),
            "Expected a regular base image in macos.directory")
    require(not base.stat().st_mode & 0o222, "Remove write permissions from the base image")
    info = json.loads(run(img, "info", "--output=json", "-f", "qcow2", base))
    require("backing-filename" not in info, "Use a standalone QCOW2 base image")
    require(info["virtual-size"] <= disk << 30, "Increase disk to fit the base image")
    return base


def qmp(stream, command):
    stream.write((json.dumps({"execute": command}) + "\n").encode())
    while True:
        reply = json.loads(stream.readline(65536))
        if "event" not in reply:
            require("return" in reply, "QEMU monitor rejected " + command)
            return reply["return"]


@contextmanager
def monitor(vm):
    with socket.socket(socket.AF_UNIX) as sock:
        sock.settimeout(4)
        try:
            sock.connect(str(vm / "qmp"))
        except (FileNotFoundError, ConnectionRefusedError):
            require(not (vm / "pid").exists(), "Cannot verify QEMU process")
            yield None
            return
        with sock.makefile("rwb", buffering=0) as stream:
            require("QMP" in json.loads(stream.readline(65536)), "Invalid QEMU monitor")
            qmp(stream, "qmp_capabilities")
            identity = qmp(stream, "query-uuid")["UUID"]
            require(uuid.UUID(identity).hex == vm.name[3:], "Unexpected QEMU UUID")
            yield stream


def save(vm, lease):
    with (vm / "pending").open("x") as f:
        json.dump({"manager": "mnemosyne-mac-v1", "lease": lease}, f)
    (vm / "pending").replace(vm / "lease.json")


def read(vm):
    require(re.fullmatch(r"sb-[a-f0-9]{32}", vm.name) and vm.is_dir() and not vm.is_symlink(),
            "Sandbox not found in this profile")
    allowed = {"lease.json", "root.qcow2", "seed.iso", "pid", "qmp", "ssh.sock"}
    for child in vm.iterdir():
        require(child.name in allowed and not child.is_symlink(), "Unexpected sandbox files")
    record = json.loads((vm / "lease.json").read_text())
    lease = record["lease"]
    require(record.get("manager") == "mnemosyne-mac-v1" and lease["id"] == vm.name
            and lease["pool"] == "macos" and lease["network"] == "user",
            "Unexpected sandbox identity")
    return lease


def entry(vm, lease):
    with monitor(vm) as stream:
        running = bool(stream and qmp(stream, "query-status")["running"])
    return {"lease": lease, "running": running}


def stop(vm):
    with monitor(vm) as stream:
        if stream:
            qmp(stream, "quit")
    for _ in range(100):
        if not (vm / "pid").exists():
            return
        time.sleep(0.05)
    raise ValueError("QEMU did not exit. Retry destroy")


def destroy(vm, lease):
    require(read(vm) == lease, "Sandbox lease changed")
    stop(vm)
    for name in ("qmp", "ssh.sock", "seed.iso", "root.qcow2", "lease.json"):
        (vm / name).unlink(missing_ok=True)
    vm.rmdir()


def seed(vm, guest):
    with tempfile.TemporaryDirectory(dir=vm) as temp:
        source = Path(temp)
        (source / "meta-data").write_text(f"instance-id: {vm.name}\nlocal-hostname: {vm.name}\n")
        (source / "user-data").write_text(guest["userData"])
        (source / "network-config").write_text(
            "version: 2\nethernets:\n  vif0:\n    match:\n"
            f"      macaddress: '{guest['mac']}'\n    set-name: vif0\n    dhcp4: true\n")
        run("/usr/bin/hdiutil", "makehybrid", "-quiet", "-iso", "-joliet",
            "-default-volume-name", "cidata", "-o", vm / "seed.iso", source)


def launch(vm, guest, base, binaries):
    binary, img, share, accel = binaries
    lease = guest["lease"]
    run(img, "create", "-q", "-f", "qcow2", "-F", "qcow2", "-b", base,
        vm / "root.qcow2", str(lease["disk"]) + "G")
    seed(vm, guest)
    arm = binary.name.endswith("aarch64")
    # BIOS GRUB on x86 cloud images can hang without a VGA device even with a serial console.
    machine = (["-machine", "virt", "-bios", "edk2-aarch64-code.fd"] if arm
               else ["-machine", "q35", "-device", "VGA"])
    cpu = "host" if accel == "hvf" else ("cortex-a72" if arm else "max")
    run(binary, "-L", share, *machine, "-accel", accel, "-cpu", cpu,
        "-m", str(lease["ram"]), "-smp", str(lease["cpu"]),
        "-nodefaults", "-display", "none", "-serial", "null", "-device", "virtio-rng-pci",
        "-drive", "file=root.qcow2,if=virtio,format=qcow2",
        "-drive", "file=seed.iso,if=virtio,format=raw,readonly=on",
        "-netdev", f"user,id=n0,hostfwd=unix:{vm}/ssh.sock-:22",
        "-device", "virtio-net-pci,netdev=n0,romfile=,mac=" + guest["mac"],
        "-qmp", "unix:qmp,server=on,wait=off", "-uuid", str(uuid.UUID(vm.name[3:])),
        "-daemonize", "-pidfile", "pid", cwd=vm)
    require(entry(vm, lease)["running"], "QEMU did not start")


def create(root, guests, base, binaries):
    created = []
    try:
        for guest in guests:
            lease = guest["lease"]
            vm = root / lease["id"]
            vm.mkdir()
            save(vm, lease)
            created.append((vm, lease))
            launch(vm, guest, base, binaries)
    except Exception:
        for vm, lease in reversed(created):
            destroy(vm, lease)
        raise


def capacity(root, existing, count, ram, disk):
    memory = int(run("/usr/sbin/sysctl", "-n", "hw.memsize")) >> 20
    used = sum(lease["ram"] for lease in existing)
    require(used + ram * count + 1024 <= memory, "Insufficient Mac RAM with 1 GiB reserve")
    require(shutil.disk_usage(root).free >> 30 >= count * disk + 1,
            "Insufficient Mac disk space with 1 GiB reserve")


def provision(root, request, existing):
    action, data = request["action"], request["data"]
    binaries = tools(request["mac"])
    count = 1 if action == "doctor" else len(data["guests"])
    require(len(existing) + count <= request["maxVMs"], "Insufficient sandbox slots")
    if action == "doctor":
        for image in data["images"]:
            base_image(root, binaries.img, image, data["disk"])
        capacity(root, existing, count, data["ram"], data["disk"])
        return "QEMU " + request["mac"]["architecture"] + " (" + binaries.accel + ")"
    guests = data["guests"]
    spec = guests[0]["lease"]
    for guest in guests:
        lease = guest["lease"]
        require(re.fullmatch(r"sb-[a-f0-9]{32}", lease["id"]) and lease["owner"] == request["owner"],
                "Invalid sandbox lease")
    base = base_image(root, binaries.img, data["image"], spec["disk"])
    capacity(root, existing, count, spec["ram"], spec["disk"])
    if action == "create":
        create(root, guests, base, binaries)


def dispatch_inventory(root, request, action):
    existing = [read(vm) for vm in sorted(root.iterdir()) if re.fullmatch(r"sb-[a-f0-9]{32}", vm.name)]
    if action == "list":
        return [entry(root / lease["id"], lease) for lease in existing
                if lease["owner"] == request["owner"]]
    return provision(root, request, existing)


def extend(vm, lease, expected, data):
    require(lease == expected and lease["expires"] > time.time() and entry(vm, lease)["running"],
            "Sandbox lease changed or expired")
    save(vm, dict(lease, expires=data["expires"]))


def dispatch(root, request):
    action, data = request["action"], request["data"]
    if action in ("preview", "create", "doctor", "list"):
        return dispatch_inventory(root, request, action)
    expected = data["lease"] if action == "extend" else data
    name = data if action == "find" else expected["id"]
    require(re.fullmatch(r"sb-[a-f0-9]{32}", name), "Invalid sandbox ID")
    vm = root / name
    if action == "find" and not os.path.lexists(vm):
        return None
    lease = read(vm)
    owned = lease["owner"] == request["owner"]
    if action == "find":
        return entry(vm, lease) if owned else None
    require(owned, "Sandbox not found in this profile")
    if action == "destroy":
        destroy(vm, expected)
    elif action == "extend":
        extend(vm, lease, expected, data)
    else:
        raise ValueError("Unknown macOS operation")


def execute(request):
    require(sys.platform == "darwin", "Run on macOS or set host, user and key for a remote Mac")
    os.umask(0o077)
    root = Path(request["mac"]["directory"])
    fd = os.open(root, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        info = os.fstat(fd)
        require(info.st_uid == os.getuid() and stat.S_IMODE(info.st_mode) == 0o700,
                "Use a private macos.directory owned by the Mac user with mode 700")
        fcntl.flock(fd, fcntl.LOCK_EX)
        return dispatch(root, request)
    finally:
        os.close(fd)


if __name__ == "__main__":
    try:
        print(json.dumps({"result": execute(json.load(sys.stdin))}))
    except (OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
        print(json.dumps({"error": str(error)}))
