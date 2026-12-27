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
removes its individual host key file.

The readiness probe waits for a successful `cloud-init status --wait` and verifies
`/etc/mnemosyne-id` against the requested ID. SSH connection errors are retried until
the deadline. A cloud-init error, including a degraded result, fails readiness.

Commands stream standard input, output and error without allocating a terminal. To run
a pipeline or redirect a file in the guest, pass `sh -c` and the entire script as a
single argument after it. The SSH process returns the guest exit code. A failed ID
check before execution returns 125. OpenSSH uses 255 for transport errors. A timeout
stops the local SSH session and proxy. A detached process in the guest can continue
until the guest is destroyed.

Uploads use recursive `scp` from a local path to a guest path. Only regular files and
directories are accepted. The runner checks for symlinks before uploading. Use a trusted
source tree that will stay unchanged during the transfer.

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

## Repeated commands

`exec` and `copy` look up the requested UUID directly and check the live and
persistent guest definitions. The cost of this lookup is independent of the
number of other domains. Volume checks across domains still run before deletion
and snapshot operations.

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
