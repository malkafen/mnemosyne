# Sandbox profiles

A profile is a trusted operator configuration for temporary VMs. Keep it separate from the
ordinary VM inventory. Start with [sandbox.example.yml](../configs/sandbox.example.yml) and
replace the example settings. Git ignores the local copy at `configs/sandbox.yml`.

For a Mac host, use the [macOS profile](sandbox-macos.md) instead of the libvirt settings below.

## Before the first run

- Use a dedicated libvirt account, storage pool and network. Restrict the account's permissions
  on the hypervisor. A profile is a policy for cooperative clients. Anyone with unrestricted
  libvirt credentials can bypass it.
- Reserve the whole address range exclusively for sandbox guests. Exclude the range from DHCP,
  static deployments and other allocators. Profile validation does not probe the network.
- Keep the base images immutable for as long as any overlay depends on them. Use a new filename
  for a replacement image. Choose a default disk size at least as large as the base image's
  virtual size.
- Keep the profile and SSH credentials outside the agent's writable workspace. Provide key
  paths only, never key material. The loader validates their syntax without opening them.

## Fields

The file holds one YAML mapping. Unknown fields, duplicate keys, explicit nulls and multiple
documents are errors. Omit an optional field to use its default. Use integers for numeric
settings.

| Field | Meaning |
| --- | --- |
| `host`, `user`, `port` | Hypervisor SSH hostname or IPv4 address, user and optional port (22). |
| `key`, `guestKey` | Absolute paths to the private SSH identities for the hypervisor and the guest. Supply the matching guest public key at `<guestKey>.pub`. Use paths containing letters, digits, slashes, underscores, dots and hyphens. |
| `owner` | Stable label identifying the operator or automation that owns these VMs. Keep it unchanged until the VMs are gone. |
| `cpuMode` | Optional [host CPU mode](configuration.md#host-cpu-mode) for all guests in the profile. Defaults to `host-model`. |
| `pool`, `network` | Existing libvirt storage pool and network names. |
| `ipRange` | Inclusive IPv4 range such as `192.0.2.10-192.0.2.19/24`. Both endpoints must be usable addresses in the same subnet. The pool can hold 1 to 4096 addresses. |
| `gateway` | Optional IPv4 router in that subnet and outside the allocation range. Omit it for a network without a default route. |
| `dns` | Optional list of unicast IPv4 resolvers, in order. Omit it or use `[]` to leave DNS unconfigured by Mnemosyne. |
| `images` | At least one OS alias mapped to a base `.qcow2` filename in the pool. Sandbox disk names are reserved. |

For agents that need host CPU instructions, set `cpuMode: host-passthrough` at the top level
of the profile. `sandbox capabilities` reports the selected mode. It applies to guests
provisioned by `create`, `run`, `up` and `reset`. Existing guests keep their CPU until replaced.
`--cpu` and `limits.maxCpu` still control the vCPU count.

`create`, `run` and `reset` write the resolvers to the guest's cloud-init network configuration.
The example uses `dns: [192.0.2.1]` and assumes that the libvirt gateway provides DNS.
Choose resolvers reachable from the guest. Setting `gateway` alone does not configure DNS,
and the static interface does not request resolvers over DHCP.

Names for the owner, pool, network and OS aliases start with an ASCII letter or digit and may
also contain dots, underscores and hyphens. They can be up to 127 characters long.

## Resource policy

Both `defaults` and `limits` are optional mappings. Each omitted setting uses the value below.
Defaults and individual requests must fit the configured limits. Lower the corresponding
default when setting a limit below it. Set limits with enough spare capacity for existing VMs.

| Setting | Default | Limit setting | Default limit |
| --- | --- | --- | --- |
| Concurrent VMs | — | `maxVMs` | 2 |
| `cpu` (vCPUs) | 1 | `maxCpu` | 4 |
| `ram` (MiB) | 1024 | `maxRam` | 4096 |
| `disk` (GiB) | 10 | `maxDisk` | 40 |
| `ttl` (lifetime) | `30m` | `maxTtl` | `2h` |

A lifetime is one positive whole number followed by `s`, `m`, `h` or `d`, such as `90s` or `1d`.
