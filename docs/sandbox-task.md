# Run a task from YAML

Copy [task.example.yml](../configs/task.example.yml) to the root of a Git
worktree as `task.yml`. Review the task and the files to upload. Use only
trusted tasks. They select files from the runner and execute shell commands
as the guest administrator. Keep keys and other credentials outside the worktree.

```bash
sandbox task -f task.yml --profile sandbox.yml --dry-run
sandbox task -f task.yml --profile sandbox.yml --timeout 20m --output ../results
```

The preview checks the profile, task, local paths and available resources.
If you specify a workspace, the CLI checks that it belongs to a Git worktree before connecting.
It returns a JSON plan without reserving a VM, uploading files or running commands.
The real run streams output and stops at the first unsuccessful step.

| Field | Behavior |
| --- | --- |
| `os` | Required image alias from the operator profile. |
| `name` | Optional guest label. |
| `cpu`, `ram`, `disk`, `ttl` | vCPU count, MiB, GiB and lease duration. Profile defaults and limits apply. |
| `cpuMode` | Defaults to the profile CPU mode. Override with `host-model` or `host-passthrough`. The latter exposes host CPU features and limits portability. |
| `workspace` | Optional Git working directory relative to the task file, within its parent tree. The [sync rules](sandbox-guest.md#incremental-project-uploads) apply. |
| `environment` | Optional [bundled environment](sandbox-environments.md). The `java-21` recipe installs OpenJDK and Maven on Debian 13 with sudo and apt. For custom names install `/usr/local/share/mnemosyne/environments/NAME.sh` in the guest image. |
| `setup`, `run` | Lists of shell commands. Supply at least one `run` step. |
| `artifacts` | Up to 128 relative paths to files or directory trees. Only the last component accepts `*` and `?`. |
| `keepOnFailure` | Set to `true` to retain a failed guest for inspection until its lease expires. Defaults to `false`. |

After readiness, the task uploads the workspace, prepares the environment and
executes setup and run steps in order. Each step starts a new `sh -ec` in
`/tmp/project` with closed stdin. Files persist between steps. Shell variables
and directory changes do not. The timeout applies per operation and is bounded
by the remaining lease.

Artifact collection runs even after a nonzero command exit, while SSH and the
lease are available. Missing patterns produce a warning. Symlinks and special
files fail the download. Use a new local directory outside the workspace
(default `artifacts-ID` in the current directory). The combined byte limit is
1 GiB by default. Change it with `--max-bytes`. A successful transfer preserves
the relative paths and reports the destination on stderr.

The CLI returns the failing step's exit code if collection and cleanup succeed.
Success always removes the guest. Use [scheduled cleanup](sandbox.md#expiry)
for retained guests and interrupted runs.
