# Changelog

This changelog lists user-visible changes in Mnemosyne. It follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- Run [`scripts/metrics/check`](README.md#code-metrics) locally to reproduce the
  `Code metrics` CI check and see suggested fixes for Java size and complexity errors.

### Changed

- Java API users must [pass an open libvirt connection to Harmonia](docs/harmonia-migration.md)
  and recompile. The CLI and inventory format are unchanged.
- Java callers of the removed 9- to 12-argument `DomainState` constructors must
  [switch to `DomainState.builder`](docs/domain-state-migration.md) and recompile.
- Removed the eight-argument Java `Guest` constructor. [Pass `null` as the ninth argument](docs/guest-migration.md)
  and recompile callers to keep SSH forwarding over TCP.

## [0.6.0] - 2026-12-29

### Upgrading from 0.5.0

- Run `--plan` before applying an inventory. Keep all groups in one YAML document,
  use integer resource sizes and ports, and set `launch: false` explicitly for
  guests that must stay off. Check the server fields listed under Changed below.
- Compare each existing root volume with the requested `disk` size. Resolve
  mismatches before creating a VM with a reused root volume.
- Check each result from `sandbox destroy`, including previews. A missing target
  produces a per-guest cleanup failure on stdout and exit code 1.

### Changed

- The [documentation](docs/index.md) now groups guides by workflow and includes
  a GitHub Pages layout with a sitemap and a machine-readable index.
- Inventory loading rejects floating-point resource sizes and port numbers (#170).
  Use integer values for `cpu`, `ram`, `disk`, `extraDisks[].size` and `port`.
- `sandbox exec --name` accepts a unique guest role. Define roles and their resources
  in a [YAML lab](docs/sandbox-lab.md) and manage the session with `sandbox up` and `down`.
- Sandbox removal cleans up provisional SSH keys left by interrupted readiness
  checks and skips files still in use (#176).
- Inventory validation rejects internal server fields (#127). On upgrade, remove
  `id`, `init`, `volPath`, `extraVolPaths`, `reusedVolPaths`, `specHash`, `cloudInitSerial`,
  `diskSource` and `interfaceNetwork` from server entries. Keep the key under `servers` as the ID.
- Empty and null inventory `launch` values default to running (#165). On upgrade,
  set `launch: false` explicitly for VMs that should stay off.
- `sandbox exec` accepts `--session SESSION` to run a command in parallel with closed
  stdin and return JSON with each guest's exit code and bounded output.
- On SIGTERM, the sandbox CLI stops its streaming SSH client and proxy so callers
  can finish reading output from cancelled commands (#171).
- `sandbox exec ID` and `copy` look up the target UUID directly, avoiding host-wide domain scans.
- `sandbox inspect ID` looks up the requested domain by UUID without reading
  unrelated guests (#173).
- The [README](README.md) now opens with the Mnemosyne banner.

### Added

- Run disposable Linux VMs with [QEMU on macOS](docs/sandbox-macos.md), locally or from CI over SSH.
- [Build a sandbox command](https://malkafen.github.io/mnemosyne/try.html) in the browser
  with the example profile and copy it to a configured runner.
- Install the [Mnemosyne sandbox skill](skills/mnemosyne-sandbox/SKILL.md) to preview
  VMs and run tests from a coding agent. [llms.txt](llms.txt) indexes the guides.
- [`sandbox task -f task.yml`](docs/sandbox-task.md) runs a disposable build with optional workspace sync, setup, artifacts and retention on failure.
- `sandbox mcp` serves guest lifecycle, command and file reading tools over stdio.
  Tool discovery includes the configured image aliases and resource limits.
- Install [development environments](docs/sandbox-environments.md) with `sandbox prepare` or `--environment` on `create` and `run`.
- Set `cpuMode: host-passthrough` on an inventory server or in a sandbox profile to expose
  host CPU features. Existing inventory VMs pick up the change after a full shutdown and start.
- `sandbox capabilities` reports positional argument counts and the required choice
  of selectors for `exec` and `destroy` (#168).
- `sandbox sync SOURCE ID:/absolute/path` uploads changed project files, respects
  Git ignore rules for untracked files and keeps guest-only files. It requires
  Git on the runner and Python 3 on the guest.
- `sandbox patch SOURCE ID:/path PATCH --base DIGEST` exports guest edits as a
  reviewable Git patch, including binary files in SHA-1 and SHA-256 repositories.
  Use the `base` returned by
  [sandbox sync](docs/sandbox-guest.md#export-guest-edits).
- `sandbox place` selects a KVM host by profile, image, CPU features and available resources.
  Use `--fleet` with operator-managed profiles and `--dry-run` to preview the selection.
  Omit the single-host `--profile` flag when using `place`.
- `sandbox destroy` accepts several IDs or `--session SESSION`. A reset keeps the
  guest in its original session so group cleanup includes its replacement.
- `sandbox up` accepts per-role `dependsOn`, `setup` and `healthcheck` in
  [YAML labs](docs/sandbox-lab.md). Setup waits for healthy dependencies
  and checks their leases before each step.
- Run [background jobs](docs/sandbox-guest.md#background-jobs) with `sandbox job-start`
  and reconnect with `job-status`, `job-logs` or `job-result`. Each result query
  has its own deadline and validates the worker's exit code.
- Run [Codex, Claude Code or a guest wrapper](docs/sandbox-agent.md) with `sandbox agent` and a prompt on stdin.
- `sandbox pull ID:/path DESTINATION` downloads test results before guest cleanup.
- `sandbox doctor [ID]` checks runner prerequisites, KVM resources, `q35` support and guest
  readiness, CPU features and name resolution. See [diagnostics](docs/sandbox.md#checking-the-runner-host-and-guest).
- `sandbox create --name LABEL` records a guest role visible in `list` and `inspect`.
  The label survives `reset`.
- `sandbox warm` preboots a pool of isolated guests. `sandbox acquire` claims one guest once
  after checking its lease, storage and readiness. Both commands recheck existing reservations
  with the saved SSH host keys.
- `sandbox create --names db,api` assigns labels in order within a shared session.
- Set `dns` in a sandbox profile to configure IPv4 resolvers for `create`, `run` and `reset`.
- [Forward a loopback TCP port](docs/sandbox-guest.md#forward-a-tcp-port) to a sandbox
  service using `sandbox forward ID --guest-port PORT`. The command checks the
  complete guest identity before binding and reports setup failures as JSON.
- `sandbox extend ID --ttl 15m` adds time to a running lease within `limits.maxTtl`.
  Reset preserves the original lease start and restore keeps the extended expiry.
- [Contributors](CONTRIBUTORS.md) lists project contributors and links to their merged pull requests.

### Fixed

- On macOS, `sandbox doctor` reports when leases in the shared directory fill
  all slots allowed by `limits.maxVMs` (#223).
- New sandboxes grant the guest user access through the guest's `kvm` group (#211).
- Sandbox placement and doctor include features inherited from the host CPU model (#210).
- Sandbox admission, placement and doctor account for reclaimable Linux host memory (#212).
- Inventory loading rejects additional YAML documents before connecting (#166).
  Combine all groups in a single list and remove document separators between them.
- Domain metadata updates preserve special characters in volume paths when a guest
  phones home or a disk is attached (#123).
- `sandbox capabilities` rejects malformed and out-of-range `--timeout` values with
  exit code 2 (#177).
- Empty cloud-init documents, including a lone `---`, report the affected template
  and VM name (#125).
- A null group `templates` block uses the default paths, including when a server
  overrides only some templates (#174).
- `sandbox restore` sets the guest clock from the runner before reporting readiness,
  even without NTP. Keep the guest SSH pin and provide GNU `date` in the image.
- Concurrent first calls to `sandbox wait` accept the same verified SSH host key
  without replacing the first pin (#167).
- A partial rollback reports each volume separately and marks only the remaining
  volumes for manual cleanup (#128).
- Empty inventory groups warn about planned deletions only when the plan lists
  affected VMs. This excludes `--no-delete` and `--join` (#175).
- Root disks must have their own `<source>`. Mnemosyne leaves the backing image path
  intact and excludes it from the list of attached disks (#124).
- Sandbox guest commands return exit code 2 and `invalid_request` for a missing
  ID, matching `inspect` (#172).
- Local and remote macOS sandboxes return exit code 2 and `invalid_request`
  for missing IDs and IDs owned by another profile (#222).
- An interrupted parallel phase waits up to 30 seconds for workers to stop before
  reporting completed operations (#129).
- Inventory preflight blocks VM creation when an existing root volume differs from
  the requested `disk` size. The volume stays unchanged (#169).
- Both `llms.txt` indexes include the [macOS guide](docs/sandbox-macos.md),
  and its page has a description for search and link previews (#224).

## [0.5.0] - 2026-12-19

### Upgrading from 0.4.0

- Verify each hypervisor SSH key in the runner's `known_hosts`. Verification now defaults to on.
- Review empty inventory groups before applying. A listed host with no servers targets
  all its managed inventory VMs for deletion. Use `--plan` to inspect the changes.
- Reserve names matching `sb-<32 lowercase hex>` for temporary guests. Rename any
  unmanaged inventory entry using that pattern before creating or adopting the VM.

### Added

- [Disposable KVM sandboxes](docs/sandbox.md) for coding agents and CI. Discover
  14 commands and their arguments as JSON with `sandbox capabilities`. Use a
  [profile](docs/sandbox-profile.md) to set image aliases, addresses and resource limits.
- Run tests with `sandbox run`, upload files and execute commands over SSH with
  per-guest host key pinning. Each guest uses a fresh QCOW2 overlay and NoCloud seed.
- Save and restore internal snapshots, reset a guest or collect expired leases.
  Cleanup verifies UUID, ownership and disk references. Scheduled cleanup is opt-in.
- Inventory runs block conflicting names, adoptions and disk growth. Even
  `--purge-disks` keeps reserved volumes the inventory did not create.
- Change a managed VM's `name` with its inventory key unchanged to rename the domain in place.
  The plan warns before a running VM is shut down for the rename and shows whether it will restart.
  Apply a rename and growth of an existing disk in separate runs.
  A shutdown timeout cancels the rename without forcing power off. Duplicate managed server IDs block planning.

- A group may hold no VMs: `servers` can be left out or written empty, where an inventory used to
  be refused with "Server list must not be empty". The group still describes the connection, and
  the run brings that hypervisor down to zero managed domains. Until now the only way to empty a
  host was to delete its group, which stops Mnemosyne from connecting to it at all and leaves its
  VMs running, managed by nothing and absent from every plan. The deletions are listed in the plan
  like any other, and `--no-delete` still skips them.
- `--no-verify` turns off the check of the hypervisors' SSH host keys.
- Settings from the environment for Docker and Kubernetes: `MNEM_SERVERS_FILE`, `MNEM_KEY`,
  `MNEM_HTTP_PORT`, `MNEM_PARALLEL`, `MNEM_INIT_TIMEOUT`, `MNEM_NO_VERIFY`. A flag wins over its variable; an empty
  variable counts as not set. `--plan`, `--join`, `--no-delete`, `--purge-disks` and `--verbose`
  stay command-line only.
- `--key` / `MNEM_KEY`: the SSH key of every group without a `key` of its own.
- `--http-port` / `MNEM_HTTP_PORT`: the seed server's port, until now fixed at 8080.
- `--init-timeout` / `MNEM_INIT_TIMEOUT`: minutes to wait for new guests to phone home, until now
  fixed at 5. A user-data that upgrades packages on a fresh image easily runs longer, and the VM
  was then left `pending` and the run exited `1` although cloud-init went on to finish.
- `compose.yml` and `.env.example` for running with Docker Compose; `.env` is git-ignored.

### Changed

- Inventory errors now identify null groups, servers and extra disks before connecting.

### Fixed

- Omit `gateway4` when no gateway is set. Netplan rejected the null value and interrupted cloud-init.
- Limit the final cloud-init poll to the time left before the `--init-timeout` deadline.

- Two groups holding a server of the same name — `web-01` on two hypervisors — overwrote each
  other's cloud-init seed: the seed server kept one seed per name, so the first guest was refused
  its seed with `404`, never phoned home, and the run waited out the full five minutes and exited
  `1`. Seeds are now kept per VM, by the token in their URL.
- Keep SSH port numbers in ASCII in libvirt URIs even when the JVM uses non-Latin digits.
- Two groups reaching one hypervisor by different addresses (`192.0.2.10` and `hv01.lan`) passed the
  same-`host:port` check, which compares the inventory as written, and each would delete the other's
  VMs as absent from the inventory. Every connection is checked, even when group labels repeat.
  After connecting, the hypervisors are now told apart by their
  host name and host UUID together, and a run where two groups reached the same one stops before
  the plan.
- Report a missing base image on an active pool without a local path even when another
  prerequisite for the VM is missing.

### Security

- Inventory fields could run a local command: `user` and `host` went into the libvirt URI
  unchecked, so a value such as `virtops@h:22/system?command=/path/x&x=` made libvirt start
  `/path/x` instead of ssh, `--plan` included. `user` and `host` are now validated and the key path
  is percent-encoded in the URI.
- The hypervisors' SSH host keys were never checked (`no_verify=1`), so anyone on the network path
  could pose as a hypervisor. They are now checked against `known_hosts` by default.

## [0.4.0] - 2026-09-29

### Upgrading from 0.3.0

- **Server ids and names are validated.** The map key and `name:` must be RFC 1123 host names:
  letters, digits, `-` and `.`, labels of 1-63 characters not starting or ending with `-`,
  253 characters in total. An inventory with `_`, spaces, `/` or an empty `name:` is now refused
  before anything connects. Check the inventory before upgrading: an existing VM with such an id
  or name has to be recreated under a valid one, since renaming through `name:` is not carried
  out yet.
- **A server whose name an unmanaged domain holds makes the run exit `1`**, `--plan` included,
  where 0.3.0 printed `no changes` and exited `0`. Adopt the domain with `--join` or rename the
  server.

### Added

- Integration tests (`mvn verify`) that run the reconciler against libvirt's in-memory test
  driver: create, phone_home, the next run's plan, update, delete, `--join`, preflight and the
  rollback of a root disk that could not be sized, with the shipped templates. CI runs them.
- Server ids and `name:` are validated as RFC 1123 host names. The name is the domain, the host
  name, the volume file and a segment of the seed URL at once; a character one of them does not
  accept used to surface only on the host, halfway through a run.

### Fixed

- A server from the inventory whose name an unmanaged domain already holds was left out of the
  plan outside `--join`, so the run printed `no changes` and exited `0` while the domain on the host
  was not Mnemosyne's and none of the inventory was applied to it. It is now listed as `unjoined`
  with a hint to adopt it with `--join`, and counts towards exit `1` like a `pending` VM. A `--join`
  run, which is the one that adopts it, does not count it.

## [0.3.0] - 2026-09-26

### Upgrading from 0.2.0

- **VMs created by 0.2.0 block the run.** They carry no `<mnem:init>`, and a managed VM of the
  inventory without one is `blocked` rather than guessed about. Add the marker to each of them,
  inside the `<mnem:mnemosyne>` element, before the first 0.3.0 run —
  `virsh metadata <domain> https://mnemosyne.dev/schema/v1 --key mnem --config --edit`
  (with `--live` as well for a running domain) and add `<mnem:init state="adopted"/>` — or
  recreate them.
- **`launch` is enforced on every run.** A managed VM that is running while the inventory says
  `launch: false` is shut down, and one that is off while it says `launch: true` is started.
  Check the plan first.
- **Exit codes are stricter.** A run with a skipped entry, a guest that never phoned home or a VM
  still `pending` now exits `1`, where 0.2.0 exited `0`. Schedulers and CI jobs that treated `0`
  as "applied" now see the difference.
- **Reused volumes are no longer deleted with their VM.** Volumes 0.2.0 recorded in
  `<mnem:disks>` are still treated as Mnemosyne's own.

### Added

- `<mnem:init>` records whether a VM's one-off initialization finished. The plan compared only
  what the domain XML says, so a VM whose cloud-init never completed — a run interrupted during the
  phone_home wait, a timeout, a forged phone_home — was reported as `no changes` from then on and
  could only be recovered by hand. A new domain is now defined with `state="pending"` and a random
  128-bit token already in its XML, so any way a run can end early leaves `pending` behind. The
  token is part of the seed URL (`<metaUrl><name>/<token>/`) and of phone_home's; a request without
  it gets `404`. On the guest's phone_home the marker becomes `state="finished"` with the time, and
  only then is the guest answered `200` (`500` if the write failed, so cloud-init retries). A VM
  found pending is listed as `pending` in the plan, never updated, and makes the run — `--plan`
  included — exit `1`. `--join` writes `state="adopted"`. A managed VM of the inventory with no
  marker, or a state Mnemosyne does not know, is `blocked`: whether it was initialized is not
  guessed. Domains created by an earlier version carry no marker and are blocked; add one with
  `virsh metadata` or recreate them.
- `extraDisks` gives a VM additional blank disks: a list of `name`, `size` and an optional
  `pool` that defaults to the VM's own. They are created as sparse qcow2 volumes named
  `<vm>-<disk>.qcow2` and attached after the root disk, and they reach the guest raw —
  partitioning and filesystems stay with the administrator. Each disk's name is written into
  the domain's `<serial>`, so the guest gets a stable `/dev/disk/by-id/virtio-<name>` that
  does not move when the target letters shift. Target names continue from the domain
  template's own disks, so a template with a cdrom or a second disk cannot collide.
  An extra disk is a copy of the template's root `<disk>`, minus `<boot>`, `<address>` and
  `<backingStore>`, so the bus and the `discard`/`cache`/`io` tuning are stated once.
- `autostart: true|false` is an optional per-VM flag mapped to libvirt's autostart.
  Left out, the domain's own setting is neither read as drift nor changed.
- An existing disk is grown when the inventory asks for more, both the root disk (`disk:`) and any
  `extraDisks` entry. The hypervisor does the work: a running domain is resized through QEMU
  (`virDomainBlockResize`), which raises a capacity-change event on the virtio device so the guest
  sees the new size without a reboot; a shut-down domain has its volume resized in the pool and
  sees it at its next boot. The size is absolute rather than a delta, so a retried run finds the
  disk already correct. Growing is ordinary drift, reported on the update line as
  `grow root disk 25G->40G` and applied like vCPU or RAM — `--plan` and the confirmation window
  are what stand in front of it. Partitions and filesystems inside the guest are untouched and
  stay with the administrator.
- A disk **larger** than the inventory asks for now stops the run instead of being reported and
  forgotten: the VM is listed as `blocked` with both sizes, and nothing is created, updated or
  deleted in any group until the inventory matches. Shrinking a disk destroys whatever sits past
  the new end, so it is never done, and an inventory that quietly disagreed with the host was the
  more dangerous of the two options.
- Every run now checks what the planned creations need from the host before applying anything:
  the storage pool, the base image `volLookup` inside it, the libvirt network, and the readability
  of the template files. Problems are printed under `Preflight` and block the entire run — including
  `--plan`, which exits non-zero — so a batch no longer fails halfway through with some VMs created
  and the rest skipped. The checks are read-only and run over the connection the plan already uses:
  one lookup per distinct pool, image and network, none at all for a group with nothing to create,
  and a pool refresh only when the image is missing from libvirt's cache.
- Preflight refuses a volume that is already attached to another domain, comparing full paths so
  two pools holding a same-named volume are not confused, and refuses two servers of one group
  that would create the same volume. Two domains backed by one qcow2 corrupt it before anything
  reports an error, so this blocks the run instead of being reported as a note. The checks now
  cover the pools of updates that add a disk, not only creations.
- `--parallel <n>` applies several VMs of a group at once. The work behind a
  `create` is a base image being copied and the work behind a `stop` is up to a minute of waiting
  for a guest to go down, and both used to be paid once per VM, in a row. The three phases keep
  their order — everything to delete, then everything to update, then everything to create, each
  finished before the next begins — because a name freed by a delete has to be free before a
  create asks for it; it is the VMs *within* a phase that now overlap, which the plan had already
  made independent of each other. Groups are still reconciled one after another. Nothing the
  operator reads changes: each entry writes its own block and the blocks are printed in the plan's
  order, so the same inventory prints the same report at `--parallel 1` and at `--parallel 8`, and
  a failure still costs its own VM and nothing else. The default is `1`, so an existing invocation
  behaves exactly as it did: applying several VMs at once spends somebody else's hypervisor, and is
  asked for rather than assumed. When raising it, libvirtd answers at most five requests per client
  connection at a time out of the box (`max_client_requests`).

### Changed

- `launch` is now reconciled on every run instead of only at creation: a managed domain
  that is shut off while the inventory says `launch: true` is started, and one that runs
  while the inventory says `launch: false` is asked to shut down and destroyed if it is
  still up after 60 seconds. Power and autostart drift are reported as ordinary `update`
  entries, so the plan gains no new category.
- A new VM now boots once regardless of `launch`, so cloud-init always configures it; one
  with `launch: false` is shut down at the end of the same run, reported under `Settled`.
  Starting an existing VM therefore needs no cloud-init seed and is never awaited.
- `applies after restart` is printed only when the domain keeps running; a VM that is shut
  down in the same pass picks up its new vCPU/RAM on the next boot anyway.
- Disks are reconciled on every run, add-only: one the inventory lists and the domain lacks is
  created and attached, to an existing VM as well as to a new one. On a running guest it is
  hot-plugged; when the hypervisor or guest cannot — most often because libvirt has no spare
  hot-pluggable PCIe port left — it is written to the persistent config anyway and reported as
  `applies after power cycle`, so the run still converges on the domain's next start. A reboot
  from inside the guest is not enough: it keeps the same QEMU process and the same devices.
  Nothing is ever detached, shrunk or deleted while the VM exists: a disk missing from the
  inventory and a changed `pool` are reported as `note` lines and left alone, and a size is
  grown or refused as described under Added. A volume that already exists under the expected
  name is reused rather than replaced, reported as `reused existing volume`. Deleting the VM
  deletes the volumes Mnemosyne created for it, and the plan names every one of them first.
- An existing disk is recognised by its `<serial>` first and by its volume file name only as a
  fallback, so renaming a VM through `name:` does not make its data disks look missing and earn it
  a second, empty set of them beside the originals.
- Disk capacities are read into the state snapshot before the plan is built, so size drift is
  decided in `Plan` alongside vCPU, RAM, power and autostart rather than in a second pass beside
  it. `DiskAudit`, which existed only to report a size mismatch nobody acted on, is gone.
- An entry preflight refuses is printed as `blocked` wherever it appears — an update or a bare
  note, not only a creation — so the plan stops describing work that is not going to happen.
- The README is a short overview with a quick start; the details moved to `docs/` — how a run
  works, cloud-init, configuration, disks and output — with mermaid diagrams of the run, the
  seed exchange and the init marker.

### Fixed

- A volume found in the pool when a VM was created is no longer recorded as created by Mnemosyne.
  Root and data volumes that already carried the expected name were reused — as intended — but
  listed in `<mnem:disks>` next to the ones Mnemosyne had made, so removing the VM from the
  inventory deleted a disk somebody had put there. Such a volume is now recorded in
  `<mnem:reused-disks>` and kept when the VM is deleted, listed under the delete as `left as is`
  (`--purge-disks` still deletes it). The report says so at creation. The record uses a
  `<mnem:volume>` element on purpose: an older build reads every `<mnem:disk>` as its own. A disk
  added to an existing VM follows the same rule, except for the volume a failed attach left behind
  in the previous run, which is still the VM's own. A creation that fails after its volumes exist
  now deletes the ones it created itself — never a reused one, and nothing while a domain of that
  name is defined; what it cannot delete is named in the report.
- A storage pool that refuses to refresh no longer costs the VM that asked. The refresh only makes
  libvirt notice volumes put in the pool's directory behind its back; everything after it talks to
  the host regardless, so a refresh that fails is now logged and stepped over. It has to be:
  libvirt refuses to refresh a pool with an asynchronous job running, and cloning a base image is
  such a job, so with several VMs being created at once in one pool the ordinary case is one of
  them refreshing while another is still copying.
- A run that finished with something undone now exits non-zero. A per-VM failure and a guest that
  never reported back over `phone_home` both still let the rest of the run finish, but both leave
  the host short of the inventory, and both used to end in exit `0` — a run in which no guest was
  configured at all was indistinguishable, to a scheduler or a CI job, from a clean one. The
  skipped entries of every group and the servers still missing from cloud-init are summed up after
  the last block and printed as `Run finished incomplete: ...`, naming both numbers because they
  need different fixes. A blocked plan and a fatal error keep their exit `1`; `--plan` and a clean
  run keep their `0`.
- A VM shut down under `Settled` is no longer called `initialized` when its cloud-init never
  finished. It is still shut down — a `launch: false` VM must not be left running against the
  inventory — but it is reported as `cloud-init did not finish`, in the one case where the
  difference is what the operator needs to see.
- An inventory where two groups target the same `host:port` is rejected before anything is
  contacted. Deletion is scoped to the host, not the group, so each group would have deleted the
  other's VMs as absent from the inventory.

## [0.2.0] - 2026-09-16

### Added

- RAM is now reconciled: a managed domain whose memory differs from the inventory
  is redefined in place, alongside the existing vCPU update. Both take effect on the
  guest's next boot.
- The plan lists the file-backed volumes that will be deleted along with each VM, so
  a `delete` entry shows exactly which disks go with it.
- CI: `spotless:check` and `clean package` run as separate jobs on push to `main` and
  on every pull request, and the shaded jar is uploaded as a build artifact.
  google-java-format is pinned to 1.22.0 in the POM instead of living in the README.

### Changed

- Completion of a new guest is tracked per server through cloud-init's `phone_home`
  instead of counting seed requests. A timeout now names the servers that never
  reported and says whether they fetched their seed at all.
- The cloud-init server handles requests on a thread pool rather than one at a time.
- The cloud-init server starts only when applying; `--plan` no longer binds port 8080.
- `logback.xml` ships inside the jar, so the Docker image no longer copies a config
  file or passes `-Dlogback.configurationFile`.
- README rewritten against the current code: state model, run sequence, flags,
  inventory reference and output samples.

### Fixed

- An invalid inventory fails with the offending field path and message instead of a
  stack trace.
- A cloud-init seed is no longer registered for servers with `launch: false`, which
  previously made the run wait for a VM that was never going to boot.

## [0.1.2] - 2026-08-04

Initial tracked release.

[Unreleased]: https://github.com/malkafen/mnemosyne/compare/v0.6.0...HEAD
[0.6.0]: https://github.com/malkafen/mnemosyne/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/malkafen/mnemosyne/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/malkafen/mnemosyne/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/malkafen/mnemosyne/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/malkafen/mnemosyne/compare/v0.1.2...v0.2.0
[0.1.2]: https://github.com/malkafen/mnemosyne/releases/tag/v0.1.2
