# Sandbox guest access

The guest transport requires OpenSSH 9+ on the runner and an SSH server with SFTP on
the guest. The runner authenticates to the hypervisor with its configured SSH key and
checks the hypervisor against the runner's `known_hosts`. The hypervisor must allow SSH
TCP forwarding to the guest's IPv4 address on port 22. The runner logs in as `admin`
with the guest identity through this connection. Both SSH clients run in batch mode and
ignore host aliases and other settings from SSH configuration files.

Use a trusted, isolated guest network for the first connection. During readiness checks,
the runner accepts the guest's first SSH host key. After a successful probe, the runner
stores the key under the sandbox ID in a private state directory. Keep that directory
across CLI invocations, including when running in a container. A new VM must have a
fresh ID even if it reuses an IP address.
A missing or changed key blocks command execution and uploads. Destroying a sandbox
removes its individual host key file. Destroy and expiry collection also reclaim
abandoned `.pending` files for that ID. Active readiness probes keep their own
temporary files until they finish.

The readiness probe waits for a successful `cloud-init status --wait` and verifies
`/etc/mnemosyne-id` against the requested ID. SSH connection errors are retried until
the deadline. A cloud-init error, including a degraded result, fails readiness.
Concurrent first waits for the same ID succeed if both probes verify the same key.
A conflicting probe fails and leaves the published key unchanged.

Single-guest commands stream standard input, output and error without allocating a terminal. To run
a pipeline or redirect a file in the guest, pass `sh -c` and the entire script as a
single argument after it. The SSH process returns the guest exit code. A failed ID
check before execution returns 125. OpenSSH uses 255 for transport errors. A timeout
or SIGTERM to the JVM stops the local streaming SSH session and proxy. A detached
process in the guest can continue until the guest is destroyed.
SIGKILL bypasses JVM shutdown hooks. Supervisors that must force termination should
start the CLI in a dedicated process group and cancel that group. Check `sandbox list`
for a retained guest and destroy it or let the collector reclaim it after expiry.

Uploads use recursive `scp` from a local path to a guest path. Only regular files and
directories are accepted. The runner checks for symlinks before uploading. Use a trusted
source tree that will stay unchanged during the transfer.

## Forward a TCP port

To reach a service on a running sandbox, keep this command in the foreground
in a separate terminal. Run `sandbox wait "$id"` first to establish the pin.

```bash
sandbox forward "$id" --guest-port 8080 --local-port 18080 --timeout 20m
```

After verifying the pinned guest key and sandbox ID, OpenSSH listens on
`127.0.0.1:18080` on the runner and forwards TCP through the hypervisor
to `127.0.0.1:8080` inside the guest. The guest SSH server must allow local TCP
forwarding. Omit `--local-port` to use the guest port on both sides. Both ports
must be in the range 1-65535. Other processes on the runner can also use the
listener. In a container it is reachable only in that network namespace.

SSH setup errors use the CLI's JSON error format without raw SSH diagnostics.
The JSON reply with `status: forwarding`, `host`, `localPort` and `guestPort`
confirms the local listener. Check application readiness separately. An occupied
port or unexpected disconnect exits with an error. Stop with Ctrl+C or let the
command exit at the earlier of the `--timeout` deadline and lease expiry. The
timeout includes SSH setup and defaults to three minutes.

## Download test results

```bash
sandbox pull "$id":/tmp/report.xml ./report.xml
sandbox pull "$id":/tmp/test-results ./artifacts
```

Pull before resetting or destroying the guest. Use an absolute guest path.
The guest needs Python 3. The runner verifies the SSH pin and guest ID, streams
regular files and directories into a temporary directory and publishes the
result only after a successful transfer. Keep the source stable during download.
Symlinks and special files are refused. File permissions and dates are not copied.

Choose a new local path or an existing directory to receive the source by name.
The parent must already exist without symlinks. Existing results are never
overwritten. Use `--max-bytes N` to change the default 1 GiB total byte limit.
One transfer accepts at most 10,000 entries including the root.
The JSON result includes the final local `path`.

## Background jobs

After `sandbox wait`, start a command on the ready guest and save its job ID.
The guest needs Linux and Python 3.6+ and must allow processes to outlive SSH logout.
Use a guest with enough lease time for both the command and result collection.

```bash
started=$(sandbox job-start "$id" --timeout 20m -- \
  sh -c 'cd /tmp/project && ./test.sh') || exit 1
job=$(printf '%s' "$started" | jq -er .job) || exit 1
sandbox job-status "$id" "$job"
sandbox job-logs "$id" "$job"
sandbox job-result "$id" "$job" --timeout 20m
```

`job-start` returns a JSON object with `id`, `job` and `status: started` after
launching a detached worker. Stdin is closed. Pass literal arguments after `--`.
The command inherits the SSH user's file creation mask. The worker keeps logs
and metadata private to that user.
If SSH disconnects before the reply, use the job ID in the `starting` event on
stderr to check status before retrying. Each new start runs another command.

`job-status` reports `running`, `finished`, `timed_out` or `interrupted` and the
`exitCode` when known. `job-logs` adds `stdout` and `stderr`, each limited to the
first 64 KiB of output decoded as UTF-8, plus `stdoutTruncated` and
`stderrTruncated`. Both commands return immediately. `job-result` waits for the
same report and exits with the command's exit code, 124 on job timeout or 1 for
an interrupted worker. A transport failure also exits 1 with an error on stderr.

The start command's `--timeout` (default 3m) limits the job to at most the
remaining lease at launch. At timeout the worker kills the command's process
group. Detached descendants outside that group can continue running. A later
extension does not extend the job. Each query has its own timeout. If a query
times out or disconnects, the job keeps running. Retry `job-result` with the
same sandbox and job IDs. The CLI rejects malformed replies and invalid exit
codes. Job state lives inside the guest and is subject to snapshot restore,
reset and destruction. Use `pull` for larger artifacts.

## Repeated commands

### Run on a session

```bash
sandbox exec --session "$session" -- hostname
```

Pass one ID, a unique `--name LABEL` or `--session SESSION`. Selectors are mutually
exclusive. Session mode selects this profile's guests
in that session and runs up to eight SSH commands in parallel with stdin closed.
Each command has its own timeout bounded by the lease. A stopped or expired guest
reports an error and the other commands continue.

The result is a JSON array sorted by ID, even for a single guest. Each item contains
`id`, `name` (null for an unlabelled guest), `exitCode`, `stdout`, `stderr`,
`stdoutTruncated`, `stderrTruncated` and `message`. A local failure or timeout returns
a null exit code, a message and empty output. Each output stream retains up to
64 KiB of UTF-8 text per guest. For more than 64 guests, the CLI divides a 4 MiB
budget per stream equally among guests. Check both truncation flags.

The CLI exits 0 if all commands succeed, 1 if any fail and 2 for an invalid
selection, including a session with no matching guests.

### Run several commands on one guest

`inspect ID`, `exec ID` and `copy` look up the requested UUID directly and check
that live and persistent leases match when both exist. `inspect` also works on
stopped or expired guests. The cost of this lookup is independent of the number
of other domains. Volume checks across domains still run before deletion and
snapshot operations.

Each invocation opens a libvirt connection and an SSH connection. For short
commands, share both connections by sending one script through `exec`. The pinned
host key and guest ID are checked before the script starts. The timeout and
lease deadline apply to the whole script.

```bash
sandbox exec "$id" -- sh -es <<'SH'
hostname
date -u
df -h /
SH
```

## Incremental project uploads

Use `sandbox sync SOURCE ID:/absolute/path` to send the current contents of a Git
working tree or a subdirectory to a running guest. The runner needs Git 2.31+ and
the guest needs Python 3.6+ with its standard library. Use a working tree owned
by the runner account, including when mounting it in a container.

```bash
sandbox sync . "$id":/tmp/project
sandbox exec "$id" -- sh -c 'cd /tmp/project && ./test.sh'
```

The destination is the project directory itself. The command creates missing
directories, refuses destination symlinks and requires a path below `/` without
`.` or `..` components. It includes tracked files with local edits and untracked
files allowed by Git's standard ignore rules, including nested `.gitignore` files.
Tracked files remain eligible even when they match an ignore rule. Check the source
for secrets first. Git metadata, submodule contents, symlinks, empty directories
and special files are skipped. File names must be UTF-8.

The runner sends a manifest over pinned SSH. The guest compares content by SHA-256
and checks the executable bit. Only missing or changed files are uploaded. Each file
is verified and replaced individually with mode `0600` or `0700`. Unrelated guest
files and files removed locally stay in place. Keep the source and destination
stable during the transfer. A failure can leave some files updated. Retry the same
command to finish.

The JSON result contains `id`, `status` (`synced`), `uploaded` (the number of files
sent) and `base` (a SHA-256 digest of the sandbox ID, guest path and sorted file
manifest). An unchanged project returns `uploaded: 0`. One timeout covers listing,
comparison and transfer, bounded by the remaining lease.

## Export guest edits

Start with an empty guest directory. Save the `base` from `sync` before asking an
agent to edit it. Keep the local working tree unchanged. Use a new patch file
outside the project in an existing directory without symlinks. Output inside
`.git` is refused.

```bash
result=$(sandbox sync . "$id":/tmp/project)
base=$(printf '%s' "$result" | jq -er .base)
sandbox exec "$id" -- sh -c 'cd /tmp/project && echo example > notes.txt'
sandbox patch . "$id":/tmp/project ../changes.patch --base "$base"
git apply --stat ../changes.patch
git apply --check ../changes.patch
```

The command compares the current local manifest against `--base` before downloading
the guest tree over pinned SSH. A mismatch stops the export. If the local files
changed, use a separate working tree matching the original sync. Repeating `sync`
can overwrite the guest edits. Stop writers in the guest before exporting.

Review the patch as untrusted input, including binary changes and new executable
files. Binary patches use the source repository's object format (SHA-1 or SHA-256).
The command never applies the patch or changes the Git index. Paths are relative to
`SOURCE`. If you synced a subdirectory, run `git apply --check --directory=SUBDIR`
with the patch path from the repository root. Git metadata is skipped. Guest-only
files matching the runner's Git ignore rules are omitted. Other guest-only files
appear as additions, including files left by earlier runs. Missing files appear
as deletions. Symlinks, special files and names with backslashes in the guest tree
stop the export.

Each tree can contain up to 256 MiB of file data by default. Change this with
`--max-bytes N`. The guest limit counts ignored files before filtering and allows
10,000 entries including directories. Leave room next to the destination for
both trees and the patch. The filesystem must support hard links. The JSON result
contains `id`, `status` (`exported`), `path` and `bytes`. An empty patch means there
are no changes to review.
