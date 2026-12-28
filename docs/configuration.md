# Configuration

[← README](../README.md)

- [Inventory](#inventory)
- [Command line](#command-line)
- [Exit codes](#exit-codes)
- [Templates](#templates)
- [Requirements](#requirements)

## Inventory

The inventory must contain a single YAML document with one **list of groups**.
Remove any `---` separators between groups. A group is one hypervisor plus a **map** of the VMs
that belong on it, keyed by server id. `volLookup`, `metaUrl` and the `templates` block may be set
once per group and are inherited by every server, which can still override them.

[`configs/servers.example.yml`](../configs/servers.example.yml) documents every field with its
default and constraints — copy it and edit:

```bash
cp configs/servers.example.yml configs/servers.yml
```

Local inventories (`configs/servers.yml`, `configs/servers_prod.yml`, `configs/servers_dev.yml`)
are git-ignored.

```yaml
- group: "hv01.example.lan"               # label shown in the plan
  host: "192.0.2.10"                      # hypervisor address
  user: "virtops"                         # SSH user
  port: 22
  key: "/home/virtops/.ssh/id_ed25519"    # private key, absolute path; ~ is not expanded
  volLookup: "debian-13-genericcloud-amd64.qcow2"   # base image in the pool
  metaUrl: "http://192.0.2.5:8080/cloud-init/"      # must be reachable from inside the guest
  servers:
    web-01.example.lan:                   # server id; also the domain name unless `name` is set
      cpu: 2                              # 1-128
      ram: 2048                           # MiB, 256-1048576
      ip: "192.0.2.40/24"                 # CIDR
      gateway: "192.0.2.1"
      disk: 30                            # GiB, minimum 10; raising it grows the disk
      pool: "default"
      network: "host-bridge"              # libvirt network name
      launch: true                        # must be running; reconciled on every run
      autostart: false                    # optional; omitted, libvirt's setting is left alone
      extraDisks:                         # optional, see docs/disks.md
        - name: data                      # -> /dev/disk/by-id/virtio-data
          size: 40                        # GiB, at least 1
        - name: logs
          size: 50
          pool: "fast-ssd"                # optional; defaults to the VM's pool
```

| Field | Level | Default | Notes |
| --- | --- | --- | --- |
| `group` | group | required | Label only. |
| `host`, `port`, `user`, `key` | group | required; `key` may come from `--key` / `MNEM_KEY` | SSH target of libvirt. `host` is a host name or IPv4 address, `user` a user name (letters, digits, `_`, `.`, `-`); anything else is refused, since both go into the libvirt URI. The SSH port uses ASCII digits in the connection URI regardless of the JVM locale. The hypervisor's host key must be in `known_hosts` ([requirements](#requirements)). Two groups with the same `host:port` are rejected. |
| `volLookup` | group / server | `noble-server-cloudimg-amd64.img` | Base cloud image; must exist in the VM's `pool`. |
| `metaUrl` | group / server | `http://127.0.0.1:80/files/` — **set it** | Base URL of the [seed server](cloud-init.md#the-seed-server), `http://<this host>:8080/cloud-init/` (the port is `--http-port`). |
| `templates` | group / server | `/app/templates/*` | Merged key by key over the defaults, see [templates](#templates). |
| `servers` | group | none | The VMs of this hypervisor, keyed by server id. May be left out or written empty — the group then holds no VMs, see [a group of no VMs](#a-group-of-no-vms). |
| `name` | server | the map key | Domain, volume and host name. Can be changed without recreating the VM. Must be an RFC 1123 host name (letters, digits, `-`, `.`); so must the map key. |
| `cpu` | server | required | 1-128. Reconciled on every run, applied on the next boot. |
| `cpuMode` | server | untouched | [Host CPU mode](#host-cpu-mode). Use `host-passthrough` or `host-model`. |
| `ram` | server | required | MiB, 256-1048576. Same as `cpu`. |
| `ip` | server | required | CIDR. Written into `network-config` at creation only. |
| `gateway` | server | none | Optional IPv4 gateway for the first boot. If omitted, Mnemosyne removes `gateway4` from the template. Provide a route to the seed server, for example via DHCP. |
| `disk` | server | `30` | Root disk in GiB, at least 10. Raising it [grows the disk](disks.md#growing-a-disk); lowering it blocks the run. |
| `pool` | server | `default` | Storage pool of the root disk. |
| `network` | server | `default` | libvirt network the first `<interface>` is attached to. |
| `launch` | server | `true` | Desired power state. Omitted, blank and null values default to running. Set `launch: false` to stop a VM. A new VM boots once regardless, for cloud-init. |
| `autostart` | server | untouched | libvirt autostart; omitted, the domain's own setting is left alone. |
| `extraDisks` | server | none | Up to 24 blank disks, see [disks](disks.md). |

`ip`, `gateway`, `name` in `user-data` and everything else rendered into cloud-init only matters on
the first boot: changing them later does not reconfigure an existing guest.

Use whole numbers for `port`, `cpu`, `ram` (MiB), `disk` (GiB) and `extraDisks[].size` (GiB).
Write `2` instead of `2.0`. A decimal value blocks the run before any hypervisor connection.

Each group, server and entry in `extraDisks` must be a mapping. A null entry is invalid,
even though the entire `servers` or `extraDisks` collection may be empty.

Only the server fields in the table are accepted. Use the key under `servers` as the server ID.
Remove any nested `id` and internal fields such as `volPath` or `init` from older inventories.
Mnemosyne rejects unknown fields before connecting to a hypervisor.

When running in Docker, `key` and template paths are paths **inside the container**.

### Host CPU mode

If a guest agent needs instruction sets missing from the virtual CPU, add these fields to
its server entry under `servers`. The vCPU count stays independent of the CPU mode.

```yaml
cpu: 4
cpuMode: host-passthrough
```

An empty or null `cpuMode` is invalid.
With `cpuMode` omitted, new VMs use the template's CPU settings (`host-model` in the shipped
template) and existing VMs keep their current settings. Set `cpuMode: host-model` explicitly
to switch back. Changing modes replaces any named CPU model and vendor. The guest keeps
its topology, NUMA layout and explicit CPU feature policies.

Review `--plan` and apply the inventory. A change to the CPU mode alone leaves a running
VM online. Shut it down fully and start it again to use the new mode. Check the flags with
`lscpu` inside the guest. With `host-passthrough`, avoid live migration unless both hosts have
identical hardware, microcode, QEMU versions and configuration. See the
[libvirt CPU mode documentation](https://libvirt.org/formatdomain.html#cpu-model-and-topology).

### A group of no VMs

`servers` may be left out, or written with nothing under it. The group is then a hypervisor that
must hold none of Mnemosyne's VMs, and the next run deletes every managed domain on it:

```yaml
- group: "hv03.example.lan"
  host: "192.0.2.30"
  user: "virtops"
  port: 22
  key: "/home/virtops/.ssh/id_ed25519"
  servers:
```

This is how a hypervisor is emptied. Deleting the group from the inventory instead stops Mnemosyne
from connecting to that host at all, so its VMs are left running, managed by nothing and absent
from every plan. Unmanaged domains are not touched either way.

Run `--plan` to review the deletion candidates. An empty group triggers a warning only when
the plan includes deletions. Both `--no-delete` and `--join` preserve the managed VMs.

## Command line

```bash
java -Djna.library.path=/usr/lib/x86_64-linux-gnu -jar target/mnemosyne-*.jar -f configs/servers.yml [flags]
```

`-Djna.library.path` points JNA at the native libvirt library: `/usr/lib/x86_64-linux-gnu` on
Debian/Ubuntu, `/usr/lib64` on RHEL/Fedora, `/opt/homebrew/lib` on macOS. The Docker image needs
none of it.

| Flag | Environment | Description | Default |
| --- | --- | --- | --- |
| `-f`, `--servers-file <path>` | `MNEM_SERVERS_FILE` | Path to the inventory YAML | `/etc/mnemosyne/servers.yml` |
| `--key <path>` | `MNEM_KEY` | Private SSH key of every group without a `key` of its own | none |
| `--http-port <port>` | `MNEM_HTTP_PORT` | Port of the [seed server](cloud-init.md#the-seed-server); `metaUrl` must point at it | `8080` |
| `-p`, `--plan` | — | Print the plan and exit without applying | off |
| `-j`, `--join` | — | [Adopt](how-it-works.md#adopting-existing-vms) matching unmanaged domains; create and delete nothing | off |
| `--no-delete` | — | Keep managed domains that are absent from the inventory | off |
| `--purge-disks` | — | When deleting a VM, also delete volumes Mnemosyne did not create — an adopted VM's disks, disks attached by hand, reused volumes. A volume another domain uses, or a [sandbox](how-it-works.md#sandbox-vms) volume, is still kept | off |
| `--parallel <n>` | `MNEM_PARALLEL` | How many VMs of a group to apply at once ([details](how-it-works.md#applying)) | `1` |
| `--init-timeout <min>` | `MNEM_INIT_TIMEOUT` | Minutes to wait for new guests to [phone home](cloud-init.md#the-seed-server), 1-1440. One deadline for the whole run; a guest still busy when it passes stays `pending` and the run exits `1` | `5` |
| `--no-verify` | `MNEM_NO_VERIFY=true` | Do not verify the hypervisors' SSH host keys against `known_hosts`. Anyone on the network path can then pose as a hypervisor; meant for a throwaway lab only | off |
| `-v`, `--verbose` | — | Debug logging, including full stack traces | off |
| `-h`, `--help`, `-V`, `--version` | — | Usage and version | — |

The settings of the place Mnemosyne runs in — a container image, a pod — can come from `MNEM_*`
variables; what a single run does (`--plan`, `--join`, `--no-delete`, `--purge-disks`,
`--verbose`) is given on the command line only. A flag wins over its variable, the variable wins
over the default, and an empty variable counts as not set. A group's own `key` wins over `--key`
and `MNEM_KEY`. `--verbose` logs every setting with where it came from:

```
Setting --servers-file = /cfg/servers.yml (MNEM_SERVERS_FILE)
Setting --parallel = 4 (command line)
Setting --http-port = 8080 (default)
```

## Exit codes

| Code | Meaning |
| --- | --- |
| `0` | The host matches the inventory: everything planned was applied and every new guest reported back |
| `1` | Nothing was applied (invalid inventory, a blocked plan, a fatal error), or the run finished incomplete — an entry was skipped, a guest never finished cloud-init, or a VM of the inventory is still [pending](cloud-init.md#initialization-marker) from an earlier run (`--plan` included) |
| `2` | Invalid command line |

## Templates

Five templates are rendered per VM. Server paths override group paths one field at a time.
An omitted or null group `templates` block uses the defaults shown below.

```yaml
templates:
  serverTmpl: "/app/templates/server.xml"             # libvirt domain XML
  volTmpl: "/app/templates/volume.xml"                # storage volume XML (root and extra disks)
  metaDataTmpl: "/app/templates/meta-data.yml"        # cloud-init meta-data
  userDataTmpl: "/app/templates/user-data.yml"        # cloud-init user-data
  networkConfigTmpl: "/app/templates/network-config.yml"   # cloud-init network-config v2
```

The defaults are where the [Docker image](../Dockerfile) puts the shipped [`templates/`](../templates).
Running the jar directly, either copy them to `/app/templates/` or point this block at your
checkout, e.g. `/home/me/mnemosyne/templates/server.xml`. Preflight refuses the run if a template
file is not readable.

Which values Mnemosyne fills in and which are passed through is described, with a diagram, in
[cloud-init → what the guest receives](cloud-init.md#what-the-guest-receives). In short:

- [`server.xml`](../templates/server.xml) and [`volume.xml`](../templates/volume.xml) are reference
  definitions meant to run unchanged on any libvirt/KVM host: no emulator path, no pinned machine
  version, no hand-assigned device addresses. Every element carries a comment explaining why it is
  there. A template lacking an element Mnemosyne must fill in is rejected by name.
- Place `<source file=''/>` directly inside the first `<disk device='disk'>`. A `<source>`
  inside `<backingStore>` belongs to the base image and stays unchanged.
- Extra disks are copies of the first `<disk device='disk'>` in `server.xml`, so `bus`, `discard`,
  `cache` and `io` set on the root disk apply to every data disk. `volume.xml` describes them too;
  they are created empty instead of cloned.
- Each cloud-init template must contain a YAML mapping. A lone `---` or `null` is invalid.
  Use `{}` for minimal meta-data or user-data. Network-config requires an `ethernets.vif0` mapping.
- [`user-data.yml`](../templates/user-data.yml) and
  [`network-config.yml`](../templates/network-config.yml) are working defaults with a placeholder
  SSH key; the `*.example.yml` files are the annotated reference.

## Requirements

**Machine running Mnemosyne:** Java 17+ (Maven to build), the libvirt client libraries
(`libvirt0`, `libvirt-clients`, `libvirt-dev`) for JNA, an OpenSSH client, an SSH key accepted by
each hypervisor, each hypervisor's host key in `known_hosts` (for a port other than 22 the entry is
`[host]:port`; `ssh -p <port> <user>@<host>` once, or `ssh-keyscan`, adds it), and port 8080
(`--http-port`) reachable from the guests. An unknown or changed host key fails the connection rather than
prompting. The Docker image contains everything but the key and `known_hosts`; mount `~/.ssh` and
run it with `--network host` so the guests can reach port 8080.

**Each hypervisor:** libvirt with KVM/QEMU reachable over SSH as `user`, a running storage pool
holding the base cloud image named by `volLookup`, and a running libvirt network named by
`network`.
