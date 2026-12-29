# Sandbox CLI

For QEMU on a Mac, follow the [local and CI setup](sandbox-macos.md).
The instructions below use a dedicated lab for disposable KVM guests. Run the jar with `sandbox` as the first
argument. It never reads the inventory or starts an HTTP server. Inventory operations
keep their normal scope, including deletion of ordinary managed VMs omitted from the inventory.
Never use an empty inventory to clean up sandboxes.

## Operator setup

1. Prepare an x86_64 KVM host, an active directory pool with an immutable cloud image
   and a dedicated active libvirt network reachable from the host. Reserve a static IPv4
   range outside DHCP. The CLI refuses a network used by an ordinary domain and a base
   directly attached to another VM. It cannot detect external address assignments or
   storage aliases. See [storage](disks.md#sandbox-storage) and the
   [lab setup example](#prepare-a-lab-pool-and-nat-network).
2. Install Java 17, libvirt client libraries, OpenSSH 9+ and genisoimage on the runner.
   Verify the hypervisor SSH host key in known_hosts. Allow SSH forwarding from the
   hypervisor to port 22 on the guest network. The guest needs cloud-init with NoCloud,
   OpenSSH, SFTP, sudo and virtio support. The seed sets up admin with passwordless sudo.
3. Copy [the example](../configs/sandbox.example.yml) to a trusted location. Set the
   [profile](sandbox-profile.md), including both identity paths and the guest public key
   alongside its private key. Keep hypervisor credentials out of guests.
4. Use one controller per hypervisor. All processes including cleanup must share one
   private, persistent `MNEM_SANDBOX_STATE` directory and the same OS account. The default
   is `~/.local/state/mnemosyne`. A file lock serializes allocation and mutations there.
   Independent state directories do not coordinate IP or quota allocation. Containers
   must mount this directory. Do not race the CLI with out-of-band libvirt changes.

### Prepare a lab pool and NAT network

On a dedicated KVM host with libvirt networking and dnsmasq installed, use the
same system connection as the runner. Check that the pool and network names are
unused and the subnet does not overlap existing routes or networks. Substitute
an unused private subnet for the documentation addresses below in both XML and
YAML. NAT allows outbound connections. It does not isolate guests from the host
or from each other.

```bash
export LIBVIRT_DEFAULT_URI=qemu:///system
virsh pool-list --all
virsh net-list --all
ip route
```

For a new directory pool, start with a verified cloud image in the current
directory. Run as an operator with permission to write the pool directory.
Check that the image's virtual size fits the profile's disk setting.

```bash
image=debian-13-genericcloud-amd64.qcow2
qemu-img info "$image"
pool=/var/lib/libvirt/images/lab-images
virsh pool-define-as lab-images dir --target "$pool"
virsh pool-build lab-images
virsh pool-start lab-images
install -m 0444 "$image" "$pool/$image"
virsh pool-refresh lab-images
virsh vol-info --pool lab-images "$image"
```

Let libvirt choose the bridge name. The network has no DHCP range because
cloud-init assigns static addresses. Mnemosyne never creates or starts it.

```bash
cat > lab-net.xml <<'XML'
<network>
  <name>lab-net</name>
  <forward mode="nat"/>
  <ip address="192.0.2.1" netmask="255.255.255.0"/>
</network>
XML
virsh net-define lab-net.xml
virsh net-start lab-net
virsh net-info lab-net
virsh net-dumpxml lab-net
```

Use these fields in the runner's [example profile](../configs/sandbox.example.yml).
Keep the gateway outside the guest range and match the prefix to the XML netmask.

```yaml
pool: lab-images
network: lab-net
ipRange: 192.0.2.10-192.0.2.19/24
gateway: 192.0.2.1
```

After a host reboot, start the pool and network again if inactive. Follow
[the workflow](#agent-workflow) to check the profile and create a guest.

### Remove the lab network

Finish [guest teardown](#teardown) for every owner first. On the hypervisor,
use `virsh -c qemu:///system list --all` and check each domain with
`virsh -c qemu:///system domiflist DOMAIN` (also with `--inactive` for persistent
definitions). Only remove the network you created once no domain uses it.
Stopping the network interrupts attached guests.

```bash
virsh -c qemu:///system net-destroy lab-net
virsh -c qemu:///system net-undefine lab-net
```

## Checking the runner, host and guest

Run `sandbox doctor` before provisioning. It validates the selected profile, looks
for `ssh`, `scp` and `genisoimage`, checks key files and connects to libvirt over
SSH with host key checking. It reports x86_64 KVM and `q35` support, CPU features
advertised by libvirt, active network and directory pool, a free slot and address,
and space for one guest with the default RAM and disk plus the usual reserves.
Every image alias gets a provisioning preflight. These checks do not create a
guest, reserve resources or change host configuration.

```bash
java -jar mnemosyne.jar sandbox doctor -f sandbox.yml
java -jar mnemosyne.jar sandbox doctor -f sandbox.yml "$id" --timeout 30s
java -jar mnemosyne.jar sandbox doctor -f sandbox.yml "$id" --dns-name service.example.com
```

With an ID, the command verifies the running lease and uses the existing SSH pin
to check guest identity, cloud-init completion, configured resolvers and the
first virtual CPU's Linux flags. The guest probe is bounded by `--timeout` and
lease expiry. A missing pin requires a separate `sandbox wait ID`. The optional
`--dns-name` runs `getent ahostsv4` in the guest for a hostname you choose. Guest
name resolution can also use local hosts files or caches. Use a trailing dot for
an absolute name. Without this flag the probe reads resolver configuration only.
If SSH succeeds but the diagnostic output is malformed or too long, check
`guest.probe` and the guest's shell startup scripts.

Read the JSON `checks` object by check name. Each entry contains a `status` and
`message`. A `failed` check sets `ok` to false and returns exit code 1. A
`warning` or `skipped` check is informational. For example, `guest.nested` checks
for `vmx` or `svm` and read/write access to `/dev/kvm` as the guest SSH user.
Launching a nested VM is outside the probe. Invalid arguments and malformed
profiles return the usual JSON error on stderr and exit code 2.

On first boot, cloud-init adds the sandbox account `admin` to the guest's `kvm`
group if that group exists. This leaves device permissions intact. Nested workloads still require
hardware virtualization, a CPU mode that exposes it and a guest kernel with KVM.
Existing sandboxes and warm guests keep their original group membership. Save any
work before recreating a sandbox or refilling the warm pool to pick up the change.

## Discovering commands

Connect a coding agent to the [MCP server](sandbox-mcp.md) with `sandbox mcp`.

Use `sandbox --help` and `sandbox create --help` without a profile. Agents can
read `sandbox capabilities` with a profile to discover commands, arguments,
options and output formats. For example, filter the JSON with
`jq '.commands.run'` to see the required options, positional arguments, command
tail and whether the output is JSON or a guest stream. Neither discovery path
contacts the hypervisor.

Each positional parameter includes an `arity` string. The value `1` means one argument,
`0..1` means at most one, and `0..*` allows a list. If a command has an `exactlyOneOf`
array, supply exactly one of its listed positional labels or option names.
For `exec`, choose one ID, `--name` or `--session`. For `destroy`, choose one or more
distinct IDs or `--session`. For example, inspect both rules with
`jq '.commands | .exec, .destroy | {parameters, exactlyOneOf}'`.

A container needs the profile and keys mounted read-only at the configured paths
and a writable state directory shared with the collector. The local file
`configs/sandbox.yml` is excluded from both Git and the Docker build context.

## Automatic host selection

Use `sandbox place` to provision one guest on a fleet of KVM hypervisors. Keep the fleet file
and the profiles under operator control outside agent workspaces. Set up one normal
[sandbox profile](sandbox-profile.md) per distinct hypervisor. Use separate networks or
disjoint address ranges. Each profile needs its own expiry collection.

```yaml
profiles:
  east: east.yml
  west: west.yml
```

```bash
sandbox place --fleet fleet.yml --os debian-13 --cpu 2 --dry-run
guest=$(sandbox place --fleet fleet.yml --os debian-13 --cpu 2) || exit 1
id=$(printf '%s' "$guest" | jq -er .id) || exit 1
alias=$(printf '%s' "$guest" | jq -er .profile) || exit 1
sandbox inspect --profile "./$alias.yml" "$id"
```

`--fleet` provides all candidate profiles. Omit `-f` and `--profile` on `place`.
The command ignores the `MNEM_SANDBOX_FILE` default and rejects an explicit single
profile. Relative profile paths resolve against the fleet file's directory.
The returned `profile` is the selected alias. Use the corresponding file with
`--profile` for all later commands. The example names each file after its alias.

The image alias and each requested `--cpu`, `--ram`, `--disk` and `--ttl` must fit the
candidate's own policy. Omitted settings use that profile's defaults. Specify
`--require-cpu avx2,aes` to require exact libvirt host feature names.
Both placement and `sandbox doctor` ask the target hypervisor to expand its host CPU
model and include inherited features. If the driver cannot expand the model, only
explicit features qualify. Each comma-separated item must be a nonempty feature
name. Verify guest-visible flags separately. If no host qualifies, the error lists each rejected alias with its reason.

Only reachable x86_64 KVM hosts that pass the normal creation preview qualify. Placement
estimates available logical CPUs by subtracting the vCPU counts of all active guests.
It subtracts a 1 GiB reserve from both available RAM and pool capacity. The host fitting the
most copies of this guest by these three resources wins. Ties favor more available RAM
and then the alphabetically first alias. `capacityAtSelection` records this snapshot.
The preview reserves nothing. Placement rechecks the winner under the allocation lock
before provisioning and never retries a create on another host. If the connection fails,
check the `selected` event on stderr and list that profile's guests before retrying.

## Multi-guest labs

Use [YAML tasks](sandbox-task.md) for single-guest builds with artifact collection.

Use [YAML sandbox labs](sandbox-lab.md) to start different guest roles in one
session with `sandbox up -f lab.yml`. After `up`, `-f` selects the lab file.
Use `--profile FILE` for the operator profile.

## Agent workflow

```bash
export MNEM_SANDBOX_FILE=/etc/mnemosyne/sandbox.yml
sandbox() { java -jar /opt/mnemosyne/mnemosyne.jar sandbox "$@"; }
sandbox capabilities
sandbox create --os debian-13 --ttl 30m --dry-run
vm=$(sandbox create --os debian-13 --ttl 30m --name client) || exit 1
id=$(printf '%s' "$vm" | jq -er .id) || exit 1
sandbox inspect "$id"
sandbox list | jq -r '.[] | select(.name == "client") | .ip'
```

Use `--name LABEL` to record a role when creating a single guest (`--count 1`).
Choose 1-127 ASCII letters, digits, dots, underscores or hyphens, starting with a
letter or digit. Labels can repeat. They leave the hostname unchanged, and commands
take the guest ID. `exec --name LABEL` also accepts a unique label. The `name`
field appears in `create`, `list` and `inspect` only for labelled guests.

For a group, use `sandbox create --os debian-13 --names db,api`. The labels must
be distinct within the request and follow the same syntax as `--name`. Omit `--name`
and either omit `--count` or set it to the number of labels. Guests share one session.
The response follows label order, including with `--dry-run`. One label returns
one object. Labels can repeat across sessions.

Use `-f FILE` or `--profile FILE` to override the profile location. The default is
`/etc/mnemosyne/sandbox.yml`. The CLI never asks for confirmation. Management commands
write one JSON value on stdout by default. `--json` is accepted explicitly. Events
and errors go to stderr. Exit 0 means success, 2 indicates invalid input and 1 indicates
operational failure. A failed request can leave resources on the host. Inspect the IDs
from stderr and use `list` before retrying.

When the requested ID is absent or belongs to another profile, guest commands
return exit code 2 with `invalid_request` and the message `Sandbox not found in this profile`.
Use `list` to recover the current ID after a reset. A failed libvirt connection
returns exit code 1 with `failed`. The [cleanup commands](#teardown) report failures per guest.

| Command | Contract |
| --- | --- |
| `capabilities` | Command metadata, OS aliases, defaults and limits. Does not connect to libvirt. |
| `create --os ALIAS` | Optional `--cpu`, `--ram` (MiB), `--disk` (GiB), `--ttl` and `--count N`. One guest returns an object. A group returns an array sharing a session ID. |
| `create ... --dry-run` | Check resource headroom, slots, addresses, network, image and key inputs. IDs and addresses are proposals without a reservation. |
| `list`, `inspect ID` | Current profile's leases. Running means the domain is active. Use `wait ID` to verify guest readiness. |
| `wait ID` | Check cloud-init completion, SSH and the guest identity. A failed readiness check retains the lease for diagnosis. |
| `destroy ID [ID...]`, `destroy --session SESSION` | Force-stop the selected guests and delete their verified snapshots, overlays and seeds. Preview with `--dry-run`. |
| `gc` | Preview expired leases. Only `gc --apply` removes them. A failed cleanup is reported separately and makes the operation exit 1. |

The sandbox count limit includes other owners and stopped or expired sandboxes on the host.
Admission checks available host RAM and free pool space with a 1 GiB reserve for each.
On QEMU hosts, admission, placement and doctor read Linux `MemAvailable` from the
hypervisor's `/proc/meminfo` over SSH using the profile credentials and strict host
key checking. This includes reclaimable memory without treating all cache as free.
The probe times out after five seconds. When SSH commands are restricted or the
measurement is unavailable, the checks fall back to libvirt's free memory count.
Per-guest limits come from the profile. These checks do not reserve future disk growth.
TTL begins at provisioning. Readiness uses `--timeout` (default 3m, maximum 7d) bounded
by the remaining lifetime. The offline `capabilities` command also validates
`--timeout` as a positive duration of at most 7d.
See [guest access](sandbox-guest.md) and [ownership](sandbox-leases.md).

## Ready guest pool

Preboot guests during idle time and claim each one once. Use the same runner, private state
directory, profile, and Mnemosyne version for all clients. Only cooperative clients can
share the pool. Direct SSH or libvirt access and older clients can change idle guests
outside the reservation checks. Stop using a pool before changing profiles or images.

```bash
sandbox warm --os debian-13 --count 2 --ttl 1h --dry-run
sandbox warm --os debian-13 --count 2 --ttl 1h
guest=$(sandbox acquire --os debian-13 --ttl 15m) || exit 1
id=$(printf '%s' "$guest" | jq -er .id) || exit 1
sandbox exec "$id" -- hostname
```

Both commands accept the same `--os`, `--cpu`, `--ram` and `--disk` options as `create`.
`warm` fills up to the requested idle count (default 1) for that shape and original TTL.
Changing the profile CPU mode excludes guests prepared with the previous mode.
The JSON array lists only the newly added guests. Before counting idle guests, `warm`
checks their reservation, storage, snapshot state and saved SSH key, then rechecks
readiness over pinned SSH. Preview checks capacity and prerequisites and skips SSH.
The allocation lock covers provisioning and readiness. Idle VMs consume slots, addresses
and resources like any other VM. Their TTL starts when they are created.

`list` and `inspect` show `warming` until cloud-init and SSH succeed, then `warm`.
An interrupted or failed readiness check leaves unclaimed guests for inspection and
cleanup. Destroy them by ID or use expiry collection. Only `acquire` makes a ready guest
available to ordinary commands. It prefers the earliest expiry matching the shape, with
at least the explicitly requested `--ttl` left (default any unexpired guest). A failed
ownership, storage, pinned SSH or readiness check blocks assignment. A missing pin
cannot be replaced during a claim. Inspect and destroy an unusable idle guest before
refilling the pool.

Acquisition returns a single ready guest with a fresh session and unchanged ID and expiry.
There is no return to the pool. Use `destroy` when finished, and run `warm` again to refill.
If the client loses its connection while claiming, check `list` before retrying.

## Expiry

Use `sandbox extend "$id" --ttl 15m` to add 15 minutes to the current expiry of a
running, unexpired sandbox. The result includes the updated `expiresAt`. The total
lifetime from `createdAt` must fit `limits.maxTtl`, including all extensions.
A reset keeps both timestamps. Restoring an older snapshot keeps the extended
expiry. Commands already in progress keep their original deadlines.

If a connection fails during an update, check `sandbox inspect "$id"` before retrying.
Each successful call adds the requested duration again.

Expiration alone does not stop a guest. Schedule `sandbox gc --apply` with the same profile,
keys and private state directory. Adapt the [service](../contrib/systemd/mnemosyne-sandbox-gc.service)
and [timer](../contrib/systemd/mnemosyne-sandbox-gc.timer) to the runner account and paths.
Preview `sandbox gc` and review the targets before enabling the timer. The example runs
once a minute. Nothing is installed automatically. Monitor nonzero exits and inspect
leftover resources after connection failures. Cleanup never sweeps disks by prefix.

## Running tests

With the shell function above, run a one-shot test or work with a ready ID.

```bash
sandbox run --os debian-13 --keep-on-failure -- bash -s < test.sh
sandbox copy ./project "$id":/tmp/project
sandbox exec "$id" -- sh -c 'cd /tmp/project && ./test.sh'
vm=$(sandbox reset "$id") || exit 1
id=$(printf '%s' "$vm" | jq -er .id) || exit 1
```

Use a literal `--` before the command. Arguments after it belong to the guest and
are never interpreted by the CLI. `exec ID` and `run` stream stdin, stdout and stderr,
returning the guest command status. Lifecycle events on stderr include the VM ID.
Use [`exec --session SESSION`](sandbox-guest.md#run-on-a-session) for parallel execution
with closed stdin and a JSON result for each guest.
`copy` uploads a local file or directory, refusing symlinks. See [SSH access](sandbox-guest.md).
Readiness and each transfer or command have separate timeouts bounded by lease expiry.

`run` creates a guest, runs the command and cleans up, including on a nonzero exit.
With `--keep-on-failure`, an unsuccessful guest remains until explicitly destroyed
or collected. A killed runner cannot guarantee cleanup. Schedule the collector.

`reset` is destructive. It checks the replacement prerequisites, deletes the old VM
and boots a clean guest with a new ID. It keeps the label, session and expiration time.
The IP may change. Provisioning can fail after deletion. Save any required artifacts first.

## Checkpoints

```bash
sandbox snapshot "$id" baseline
sandbox snapshots "$id"
sandbox restore "$id" baseline
```

Use a running sandbox. Restore discards later guest changes. The ID and expiry stay
the same. Destroy, reset and expiry collection remove verified internal snapshots.
[Snapshot storage and safety](sandbox-snapshots.md) describes ownership checks.


## Teardown

Use the latest ID, especially after reset. Review the preview before deletion.

```bash
sandbox destroy "$id" --dry-run
sandbox destroy "$id"
```

To remove several guests, pass distinct IDs or the session returned by
`create --count N`. Each command uses one connection and one allocation lock.

```bash
sandbox destroy "$first" "$second" --dry-run
sandbox destroy --session "$session" --dry-run
sandbox destroy --session "$session"
```

One explicit ID returns an object. Multiple IDs return an array in request order.
A session always returns an array, empty if no matching guests remain in this
profile. Selection is limited to the profile's owner, pool and network.
A preview checks each guest and reports `would_destroy`. A successful deletion
reports `destroyed`. An unknown ID, a failed check or a failed deletion reports
`cleanup_failed` with a message. Processing continues and the command exits 1
if any guest failed. Invalid arguments stop the entire request before deletion.
