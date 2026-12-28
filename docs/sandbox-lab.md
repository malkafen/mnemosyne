# YAML sandbox labs

Define one guest per role in a separate [lab file](../configs/lab.example.yml).
The operator [profile](sandbox-profile.md) supplies the hypervisor, images, network,
credentials, defaults and limits for every guest. Keep it outside the project.

```yaml
sandboxes:
  database:
    os: debian-13
    ram: 2048
  backend:
    os: debian-13
    cpu: 2
    disk: 12
    ttl: 30m
```

Use one nonempty `sandboxes` mapping. Role names start with a letter, end with
a letter or digit and contain up to 63 ASCII letters, digits or hyphens. Names
must be unique ignoring case. The name `localhost` is reserved.
Each role requires an `os` alias and may set `cpu`, `ram` (MiB), `disk` (GiB)
and `ttl`. Omit optional fields to use profile defaults. Unknown fields, duplicate
keys, nulls and extra YAML documents are errors.

```bash
export MNEM_SANDBOX_FILE=/etc/mnemosyne/sandbox.yml
sandbox up -f lab.yml --dry-run
guests=$(sandbox up -f lab.yml) || exit 1
session=$(printf '%s' "$guests" | jq -er '.[0].session') || exit 1
sandbox exec --name backend -- getent hosts database
sandbox down --session "$session" --dry-run
sandbox down --session "$session"
```

After `up`, `-f` and `--file` select the lab. Use `--profile FILE` for the
operator profile or put the profile's `-f FILE` before `up`.

Each `up` creates a new session and returns a JSON array in file order, even
for one role. The runner checks aggregate memory and storage, available slots,
addresses and each image before booting the first guest. A preview reserves
nothing. A provisioning failure triggers cleanup of guests already created in
this request. A readiness failure retains the guests for diagnosis. Inspect
stderr events and `sandbox list` for IDs and the session before retrying.

Cloud-init appends the session's role names and IPv4 addresses to each guest's
`/etc/hosts`. The guest hostname stays unchanged. A lab reset keeps its IP so
peers can still reach it. Entries are static. Destroying a single guest or
collecting an expired lease can leave stale addresses in the remaining guests.
Use the same TTL for roles that must remain available together and tear down
the entire session when finished.

`exec --name LABEL` requires exactly one matching name across the profile.
If multiple sessions use that label, choose the ID from the returned array and
use `exec ID`. `down --session` uses the same ownership checks and output as
`destroy --session` and accepts any session in this profile.

## Preparing services in dependency order

Each role can declare a list of `dependsOn` role names, an ordered `setup` list
of shell commands and a single `healthcheck` command. This example assumes an
image with PostgreSQL and its client tools installed.

```yaml
sandboxes:
  backend:
    os: debian-13
    dependsOn: [database]
    setup:
      - getent hosts database
      - mkdir -p "$HOME/build"
  database:
    os: debian-13
    setup:
      - sudo -n systemctl start postgresql
    healthcheck: pg_isready -q
```

Use exact role names. Before connecting to the hypervisor, `up` rejects unknown
or duplicate dependencies, cycles and empty commands. A dry run validates the
plan and performs normal resource checks without running guest commands.
For labs using these fields, the preview includes the one-based `setupOrder`,
`dependsOn`, the `setupSteps` count and a `healthcheck` boolean for each role.
It omits the command text.

The runner boots all guests with the same hosts file, then prepares one role at a
time. Each dependency must pass SSH and cloud-init readiness, finish its setup
and pass its optional health check before the dependent role's setup can start.
In this example the database becomes ready first. The response still lists
`backend` first. Setup and health checks run only during `up`. A `reset` starts
a fresh guest without replaying them.

Treat the lab file as executable code. Each command runs once in a separate
`sh -c` on the pinned guest as `admin`, except for health checks, which may run
repeatedly. Quote YAML strings that look like booleans or numbers. Commands have
closed stdin and their output is discarded. Write any needed logs inside the guest.

After SSH readiness, setup and health checks share one `--timeout` budget per
role, limited by the shortest remaining lease among the role and its direct
dependencies. The runner rechecks that these guests are still running under
the same leases before each command. A nonzero setup exit stops preparation. A health
check retries every half second until it exits zero or times out. Exit codes
125 and 255 stop the check immediately because they can indicate an identity
or SSH failure. On failure, `up` retains all guests for inspection and reports
their IDs and session on stderr.
