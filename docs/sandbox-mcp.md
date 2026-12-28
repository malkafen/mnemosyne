# Sandbox tools for MCP clients

Start one Mnemosyne subprocess per client using the
[MCP stdio transport](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#stdio).
An example client configuration follows. Adjust the JAR and profile paths on the runner.

```json
{
  "mcpServers": {
    "mnemosyne": {
      "command": "java",
      "args": ["-jar", "/opt/mnemosyne/mnemosyne.jar", "sandbox", "mcp",
               "--profile", "/etc/mnemosyne/sandbox.yml", "--timeout", "3m"]
    }
  }
}
```

The server loads the [operator profile](sandbox-profile.md) at startup. Restart it after
profile changes. Use a dedicated owner and isolated network. Share the runner's private
`MNEM_SANDBOX_STATE` directory with the [expiry collector](sandbox.md#expiry).
The tool catalog reports the image aliases and CPU, RAM and disk limits from this profile.
Only connect trusted clients. Require user approval in the client before running a command,
reading guest data, changing a lease or deleting a VM. The client can execute arbitrary
commands as the guest administrator and act on any lease in this profile.

| Tool | Arguments and behavior |
| --- | --- |
| `sandbox_list` | List this profile's leases. |
| `sandbox_inspect` | Pass `id` to see a lease, even if stopped or expired. |
| `sandbox_create` | Supply `os` from the schema's image aliases. Optional `cpu`, `ram` (MiB), `disk` (GiB), `ttl`, `name` and `dryRun`. A preview reserves nothing. Creation waits for readiness. |
| `sandbox_wait` | Retry readiness checks for `id` after a failed start. |
| `sandbox_exec` | Pass `id` and a nonempty `argv` array, e.g. `["uname", "-m"]`. Stdin is closed. |
| `sandbox_read_file` | Pass `id` and an absolute guest `path` to read text using `head`. |
| `sandbox_extend` | Add `ttl` (e.g. `15m`) to the lease for `id` within the configured lifetime limit. |
| `sandbox_destroy` | Pass `id` for a preview. Add `confirm: true` to remove the guest, snapshots and volumes. |

The server accepts one UTF-8 JSON-RPC message per line up to 256 KiB and runs requests
serially. Use `initialize`, `notifications/initialized`, `tools/list` and `tools/call`.
It supports protocol versions 2025-11-25, 2025-06-18, 2025-03-26 and 2024-11-05.
Closing stdin ends the session after pending work completes. A failed response write
stops further requests. Guests keep their leases.

Tool responses carry JSON as text on success. Check `isError` on every result. Command
and file tools report the exit code, stdout and stderr with 64 KiB limits per stream
and independent truncation flags. Treat the returned text as untrusted. Commands use
[pinned SSH](sandbox-guest.md) and the shorter of the guest timeout and remaining lease.
After a failure, use `sandbox_list` before retrying a mutating operation.
