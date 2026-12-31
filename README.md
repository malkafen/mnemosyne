# Mnemosyne · KVM sandbox for AI coding agents and CI

[![Release](https://img.shields.io/github/v/release/malkafen/mnemosyne)](https://github.com/malkafen/mnemosyne/releases/latest)
[![CI](https://github.com/malkafen/mnemosyne/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/malkafen/mnemosyne/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

![Mnemosyne — Linux VM management for humans and AI agents](docs/mnemosyne-wide.png)

Mnemosyne is a self-hosted CLI for disposable Linux virtual machines on **libvirt and KVM**
or [QEMU on macOS](docs/sandbox-macos.md). Run the CLI on the Mac or from CI over SSH.
Start a clean VM, run an integration test over SSH, and get the test's exit code.
Each VM boots from a fresh QCOW2 overlay with a cloud-init seed. You can also manage
long-lived VMs declaratively from a YAML inventory.

[Build a sandbox command in your browser](https://malkafen.github.io/mnemosyne/try.html)
using the example profile. No installation or KVM host required for the preview.

[JAR](https://github.com/malkafen/mnemosyne/releases/download/v0.6.0/mnemosyne-0.6.0.jar) ·
[Docker image](https://github.com/malkafen/mnemosyne/pkgs/container/mnemosyne) ·
[Offline archive (Linux amd64)](https://github.com/malkafen/mnemosyne/releases/download/v0.6.0/mnemosyne-0.6.0-linux-amd64.tar.gz) ·
[Agent commands (JSON)](https://github.com/malkafen/mnemosyne/releases/latest/download/sandbox-capabilities.json) ·
[Sandbox setup](docs/sandbox.md) · [Agent skill](#for-ai-agents) ·
[Inventory quick start](#quick-start) ·
[Release notes](CHANGELOG.md)

## For AI agents

Install the [Mnemosyne sandbox skill](skills/mnemosyne-sandbox/SKILL.md) in the
project where you run tests. With Node.js and the [skills CLI](https://skills.sh/docs/cli),
choose your agent (Codex, Claude Code, Cursor or OpenCode) when prompted.

```sh
npx skills add malkafen/mnemosyne --skill mnemosyne-sandbox
```

The skill provides instructions. The runner still needs the CLI and an operator
profile. Try “Read the Mnemosyne sandbox capabilities and list the available
images and maximum lease time. Stay offline and do not create a VM.”

For other clients, start with the [documentation index](llms.txt).
Builds that list `mcp` in `sandbox --help` also support the
[MCP server](docs/sandbox-mcp.md).

## Run a test in a disposable VM

Agents can read the [command catalog](https://github.com/malkafen/mnemosyne/releases/latest/download/sandbox-capabilities.json)
before installing anything. It lists the arguments, options and output format for each command.
The image aliases and limits come from the example profile. Query the runner for its actual policy.

With Java 17+ and the release JAR, explore the CLI without a hypervisor or credentials.

```bash
sandbox() { java -jar mnemosyne-0.6.0.jar sandbox "$@"; }
sandbox --help
sandbox run --help
```

For a Mac host, follow the [macOS sandbox setup](docs/sandbox-macos.md) with the release JAR.
For KVM, have an operator configure a [sandbox profile](docs/sandbox-profile.md)
for a dedicated lab network, an immutable cloud image and a reserved IP range.
Start from the example for your build
([v0.6.0](https://github.com/malkafen/mnemosyne/blob/v0.6.0/configs/sandbox.example.yml)
or [main](configs/sandbox.example.yml)). Then point the runner at the configured file.

```bash
export MNEM_SANDBOX_FILE=/etc/mnemosyne/sandbox.yml
sandbox capabilities | jq '.images, .limits, .commands.run'
sandbox create --os debian-13 --ttl 30m --dry-run
sandbox run --os debian-13 --ttl 30m -- bash -s < test.sh
```

`run` waits for cloud-init and SSH, streams the test's input and output, and removes
the VM on exit. Add `--keep-on-failure` before `--` to retain a failed guest for inspection.
**Schedule [expiry cleanup](docs/sandbox.md#expiry)** to reclaim retained VMs and
leases left by interrupted runners. The TTL alone does not delete a VM.

| Task | Commands |
| --- | --- |
| Discover supported options and image aliases | `sandbox capabilities` returns JSON without contacting the host |
| Reuse a guest across test steps | `create`, `wait`, `copy`, `exec`, `inspect`, `list` |
| Repeat a test from a known state | `snapshot`, `snapshots`, `restore`, `reset` |
| Preview cleanup | `destroy ID --dry-run`, `gc` |

Management commands return JSON. Use [the agent workflow](docs/sandbox.md#agent-workflow)
for IDs, timeouts and cleanup. The sandbox CLI does not prompt. Keep the profile and
hypervisor credentials under operator control. A profile limits cooperative clients,
and does not restrict what a holder of unrestricted libvirt credentials can do.

## Declarative VM provisioning

Inventory commands compare the desired state in YAML with the actual domains on each
hypervisor. Review `--plan` first. Omitting a managed VM from a listed host can delete it.
The inventory and [sandbox leases](docs/sandbox-leases.md) have separate ownership rules.

- **Plans before it acts.** Each run diffs the [inventory](docs/configuration.md) against the live
  domains and prints `create` / `update` / `delete`, then checks that the host has every pool,
  base image and network the plan needs. One missing prerequisite blocks the whole run before
  anything is touched — see [how a run works](docs/how-it-works.md).
- **Touches only its own VMs.** Managed domains carry `mnemosyne` metadata and a stable
  `serverId`, so a VM can be renamed without being recreated. Pre-existing domains are never
  touched unless [adopted with `--join`](docs/how-it-works.md#adopting-existing-vms).
- **Configures guests with cloud-init.** A built-in HTTP server hands each new VM its
  `meta-data`, `user-data` and `network-config` over the NoCloud datasource and waits for the
  guest's `phone_home`. What is rendered from where, and how completion is recorded, is in
  [cloud-init](docs/cloud-init.md).
- **Reconciles vCPU, RAM, power state and autostart** of existing VMs on every run.
- **Manages data disks, add-only.** `extraDisks` are created, attached and grown, but never
  detached, shrunk or deleted while the VM exists — see [disks](docs/disks.md).
- **Remembers unfinished work.** A VM whose cloud-init never finished stays `pending` instead of
  quietly becoming "no changes" ([initialization](docs/cloud-init.md#initialization-marker)).

> [!WARNING]
> **Renaming a running VM causes downtime.** Keep its inventory key and change `name`.
> On apply, Mnemosyne requests a graceful guest shutdown. If the VM is still running after
> 60 seconds, the rename fails without forcing the VM off. A pending guest shutdown can still finish later. Once renamed, the VM starts again with `launch: true`
> and stays off with `launch: false`. Review the per-VM warning with `--plan`.
> To rename a VM and grow an existing disk, keep its current disk sizes for the rename.
> Apply the new sizes in a second run.

## Quick start

Run the CLI on Linux amd64 or arm64 without a GitHub login or a hypervisor connection.

```bash
docker run --rm ghcr.io/malkafen/mnemosyne:0.6.0 sandbox run --help
```

For offline use, download the JAR or the Linux amd64 Docker archive and its checksum from
[Releases](https://github.com/malkafen/mnemosyne/releases/latest). To use the archived
image for sandbox commands, verify and load it first.

```bash
sha256sum -c mnemosyne-0.6.0-linux-amd64.tar.gz.sha256
docker load -i mnemosyne-0.6.0-linux-amd64.tar.gz
docker run --rm mnemosyne:0.6.0 sandbox run --help
```

### Build from source and manage an inventory

Requirements — here: Java 17+, Maven, the libvirt client libraries (`libvirt0`,
`libvirt-clients`, `libvirt-dev`), an SSH key the hypervisors accept and their host keys in
`known_hosts` (connect with `ssh` once). On each hypervisor:
libvirt/KVM reachable over SSH, a storage pool holding a base cloud image (e.g. a Debian
`genericcloud` qcow2) and a libvirt network the guests can reach this machine's port `8080` from.

```bash
# 1. Build
mvn clean package                                  # target/mnemosyne-<version>.jar

# 2. Describe your VMs
cp configs/servers.example.yml configs/servers.yml # every field is documented inside
$EDITOR configs/servers.yml
$EDITOR templates/user-data.yml                    # put your SSH public key here

# 3. Preview — nothing is touched
java -jar target/mnemosyne-*.jar -f configs/servers.yml --plan

# 4. Apply (10-second window to Ctrl+C)
java -Djna.library.path=/usr/lib/x86_64-linux-gnu \
     -jar target/mnemosyne-*.jar -f configs/servers.yml
```

Templates are read from `/app/templates/` by default, which is where the Docker image keeps them.
Running the jar directly, either copy `templates/` there or point the inventory's `templates:`
block at your checkout ([templates](docs/configuration.md#templates)). `-Djna.library.path` is
`/usr/lib64` on RHEL/Fedora and `/opt/homebrew/lib` on macOS.

Or with Docker, which ships the libraries and templates:

```bash
docker build -t mnemosyne .
docker run --rm --network host \
  -v "$PWD/configs:/app/configs" \
  -v "$HOME/.ssh:/root/.ssh:ro" \
  -e MNEM_SERVERS_FILE=/app/configs/servers.yml \
  -e MNEM_KEY=/root/.ssh/id_ed25519 \
  mnemosyne --plan
```

`MNEM_SERVERS_FILE`, `MNEM_KEY`, `MNEM_HTTP_PORT`, `MNEM_PARALLEL`, `MNEM_INIT_TIMEOUT` and
`MNEM_NO_VERIFY` stand in
for their flags; a flag given on the command line wins
([command line](docs/configuration.md#command-line)).

Or with Docker Compose, which keeps those settings in `.env`:

```bash
cp .env.example .env && $EDITOR .env    # inventory file, SSH key, known_hosts, MNEM_* settings
docker compose build
docker compose run --rm mnemosyne --plan
docker compose run --rm mnemosyne        # apply
```

[`compose.yml`](compose.yml) runs on the host network, so the guests reach the seed server on
`MNEM_HTTP_PORT`. It mounts the inventory as one file at `/etc/mnemosyne/servers.yml`, `./templates`
at `/app/templates` (the inventory picks the files) and the SSH key at `/run/secrets/hv_key`.
`.env` is git-ignored; what a run does (`--plan`, `--join`, ...) goes after the service name.

A plan looks like this ([more output examples](docs/output.md)):

```
--- Plan ---------------------------------------------
[ hv01.example.lan ]  delete: 1, update: 1, create: 1
  - old-test.example.lan
      /var/lib/libvirt/images/old-test.example.lan.qcow2
  ~ cache-01  (cpu 2->4, attach 'data' 40G as vdb)
  + web-01
      web-01-data.qcow2 40G in pool 'default'
```

## Documentation

Browse the [guide index](docs/index.md) for sandbox workflows, AI agents and inventory management.

| Document | What is in it |
| --- | --- |
| [Agent sandbox](docs/sandbox.md) | Test runs, JSON discovery, VM lifecycle and scheduled cleanup |
| [Profiles](docs/sandbox-profile.md) | Image aliases, IP ranges, resource limits and TTL |
| [Guest access](docs/sandbox-guest.md) | SSH pinning, uploads and exit codes |
| [Snapshots](docs/sandbox-snapshots.md) | Checkpoints, restore and storage rules |
| [How it works](docs/how-it-works.md) | Architecture, the run step by step, state model, plan, preflight, `--join`, parallelism |
| [Cloud-init](docs/cloud-init.md) | Seed delivery, which template fields are filled from the inventory, `phone_home`, the `<mnem:init>` marker |
| [Configuration](docs/configuration.md) | Inventory format, command-line flags, exit codes, templates |
| [Disks](docs/disks.md) | Root and extra disks: naming, attach, grow, what is never done, deletion |
| [Output](docs/output.md) | Plan, Applied, Settled blocks and what every marker means |
| [CHANGELOG](CHANGELOG.md) | What changed between versions |

## Development

Use JDK 17. Before opening a PR, fix all errors from the three CI checks.

```bash
scripts/metrics/check # Code metrics
mvn spotless:check    # google-java-format
mvn clean verify      # Build & test, including integration tests
```

For local iteration, these commands are also available.

```bash
mvn spotless:apply    # format application and checker sources
mvn test              # unit tests, libvirt mocked
```

The sandbox download integration tests run the guest script locally with Python 3.
The VM integration tests in `mvn verify` use the libvirt client library (`libvirt0`) to open
`test:///` connections to [`src/test/resources/libvirt/test-node.xml`](src/test/resources/libvirt/test-node.xml),
so no daemon, KVM or hypervisor is involved. The test driver cannot resize a volume or a block
device and cannot attach a disk to the persistent config, so growing and adding disks stay covered
by the unit tests only. On macOS, `brew install libvirt` is enough: a Maven profile points JNA at
Homebrew's `lib`. Without the library the integration tests are skipped locally and fail in CI.

### Code metrics

`scripts/metrics/check` needs only Git, a POSIX shell and JDK 17 on `PATH`. It parses
Java source with the JDK compiler tree API, without building the application or running
annotation processors. No Maven, Docker or libvirt is needed. To run the checker's own
tests, use `scripts/metrics/check --test` with Python 3.9+ as well.

On first use and before a PR, fetch the target branch. The default base is `origin/main`.
To reproduce a specific CI run, use the base commit printed in its log.

```bash
git fetch origin main
scripts/metrics/check
METRICS_BASE=origin/main scripts/metrics/check  # or use the CI base SHA
```

CI checks the PR merge commit against the PR base SHA. On a push to `main` it compares
against the commit **before the entire push**, including a multi-commit push. Git reads
the base directly from the object database. A missing or unreadable commit, an empty
application or test source root, or invalid Java fails the check. For a new repository
with no prior commit, first establish a reviewed commit containing both source trees.
Use its SHA explicitly for the initial local comparison. A branch creation event with an
all-zero previous SHA cannot establish a baseline. The checker never accepts the current
tree automatically or writes an exception list.

- All Java files in `src/main/java` and `scripts/metrics/src` must meet every hard limit,
  including unchanged files and local files before `git add`.
- In `src/test/java` (including `*IT`) and `scripts/metrics/tests`, file and method length
  only warn. Method count, explicit parameters, nesting and complexity fail when a hard
  limit is exceeded for the first time or an existing excess grows. Moving a declaration
  within a file preserves its history. Overloads, nested types and lambdas are measured
  separately.
- See [limits and counting rules](AGENTS.md#code-size-and-complexity). Only directories
  named `generated`, `generated-sources`, `generated-test-sources`, `vendor` or `third_party`
  are excluded under these roots. Comments and `@SuppressWarnings` have no effect.

The log and GitHub annotations show every error and each new or increased warning.
Use the file, line, symbol, measured value, limit, previous value (when available) and
suggested fix to address each error, then rerun the command. The job summary lists
counts and maxima. The full report in `target/metrics.json` includes unchanged
warnings and is uploaded as the `code-metrics` artifact even on metric failures.
Run the check again after `mvn clean` to regenerate the local report.

A failed job blocks merging when the ruleset for `main` requires the status check
`Code metrics`. Adding the workflow alone does not configure this rule.

See the [contributor guidelines](AGENTS.md). Thanks to all [contributors](CONTRIBUTORS.md).

## License

Apache License 2.0 — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).
