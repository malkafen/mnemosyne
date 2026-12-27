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
