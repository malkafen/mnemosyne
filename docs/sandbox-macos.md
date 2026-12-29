# Linux sandboxes on a Mac

Use the same `sandbox` commands on the Mac itself or from a CI runner over SSH.
The Mac runs QEMU as the selected user. Each guest boots from a fresh QCOW2
overlay and a NoCloud ISO built with `hdiutil`. No libvirt daemon or KVM is required.
The inventory in `servers.yml` still targets libvirt.

## Prepare the Mac

1. Install the Xcode Command Line Tools for `/usr/bin/python3` (3.9 or later) and
   install QEMU with `brew install qemu`. Use a QEMU build with user networking,
   Unix socket host forwarding and the firmware for your guest architecture.
2. Download a trusted Linux cloud image with cloud-init, SSH, SFTP and virtio
   support. For example, use the [Debian 13 cloud images](https://cloud.debian.org/images/cloud/trixie/latest/).
   Verify the image against the publisher's checksums. Choose arm64 for Apple
   silicon or amd64 for Intel.
3. Create a private directory as the account that runs QEMU and put the standalone
   base image there. Keep it read-only while overlays depend on it.

```sh
mkdir -m 700 "$HOME/mnem"
image=debian-13-genericcloud-arm64.qcow2
install -m 400 "$image" "$HOME/mnem/$image"
printf '%s\n' "$HOME/mnem"
```

Use the printed absolute path for `macos.directory`. The directory must belong to
the Mac user, have mode 700 and fit within 58 characters so the guest sockets fit
in macOS Unix socket paths. Use letters, digits, underscores, dots, slashes and
hyphens. Keep other files and out-of-band VMs out of this directory.

## Choose where to run the CLI

The machine running Mnemosyne needs Java 17+, OpenSSH and a guest SSH key pair.
Download the [0.6.0 JAR](https://github.com/malkafen/mnemosyne/releases/download/v0.6.0/mnemosyne-0.6.0.jar)
and use the [matching macOS profile](https://github.com/malkafen/mnemosyne/blob/v0.6.0/configs/sandbox.macos.example.yml).
Set `guestKey` to the absolute private key path on the runner and put the public
key at `<guestKey>.pub`.
Only the public key goes into cloud-init.

For **local use**, run the JAR on the Mac and omit `host`, `user`, `port` and `key`.

For **CI over SSH**, enable Remote Login for the Mac account, verify its SSH host
key in the runner's `known_hosts` and add these fields at the top level of the
profile. The Mac needs Python and QEMU. Java runs on the CI runner.

```yaml
host: mac.example.com
user: deploy
port: 22
key: /keys/mac
```

Both variants use the [usual resource limits](sandbox-profile.md#resource-policy)
and image aliases. Use an OS image matching `macos.architecture` in each profile.

| Setting | Behavior |
| --- | --- |
| `macos.architecture` | `aarch64` (default) or `x86_64` |
| `macos.acceleration` | `auto` uses HVF when the Mac exposes hardware virtualization for the selected architecture and TCG otherwise. Set `hvf` to require acceleration or `tcg` to force software emulation. |
| `macos.qemuPrefix` | Optional absolute prefix containing `bin/qemu-img`, the system emulator and `share/qemu`. Defaults to Homebrew in `/opt/homebrew` or `/usr/local`. |

Omit the libvirt settings `pool`, `network`, `ipRange`, `gateway`, `dns` and
`cpuMode`. Each VM has a separate QEMU user network with DHCP. The same internal
address can appear in multiple guests. SSH reaches each VM through its private
Unix socket on the Mac. No inbound guest port is published on the LAN.
User networking permits outbound access, including access to the host.
Use a dedicated Mac account and trusted workloads.

## Run a guest

Guest commands such as `inspect` and `exec` return exit code 2 with
`invalid_request` if the ID is missing, has been deleted or belongs to another
owner. Use `sandbox list` to find a current ID. A host connection failure
returns exit code 1 with `failed`.

Set `MNEM_SANDBOX_FILE` to your configured profile. Keep the same private
`MNEM_SANDBOX_STATE` directory for all commands that use a given guest's SSH pin.

```sh
sandbox() { java -jar mnemosyne-0.6.0.jar sandbox "$@"; }
sandbox doctor
sandbox create --os debian-13 --dry-run
sandbox run --os debian-13 --timeout 10m -- uname -m
```

`run` returns the command's exit code and removes the VM. Emulation can take several
minutes to boot. For an interactive workflow, capture the ID returned by `create` with `jq`.

```sh
id=$(sandbox create --os debian-13 --timeout 10m | jq -er .id)
sandbox list
sandbox exec "$id" -- cat /etc/os-release
sandbox destroy "$id" --dry-run
sandbox destroy "$id"
```

If readiness times out, use `sandbox list` and `sandbox wait "$id" --timeout 10m`.
Schedule [expiry cleanup](sandbox.md#expiry) for interrupted jobs. Keep the same
`owner` and directory for cleanup. Capacity checks count leases across owners in
that directory. Like `sandbox create --dry-run`, `sandbox doctor` checks for a
free slot under `limits.maxVMs` and enough RAM and disk for one guest with the
profile defaults. Neither command reserves a slot.

The Mac serializes operations with a directory lock. Removal checks the stored
lease and the running VM's UUID through the QEMU monitor.
If identity cannot be verified, inspect the VM on the Mac before retrying.

Use `sandbox capabilities` for the profile's commands. Multi-VM labs, placement,
warm pools, reset and snapshots require a libvirt profile.
