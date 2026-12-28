# Run an agent inside a sandbox

Use a running sandbox with a guest-side agent account. Configure provider
authentication in the guest before starting. Mnemosyne never forwards the
runner's API credentials, SSH agent or CLI login. Review the workspace before
uploading it and only use code you trust with the configured provider.

```bash
sandbox agent "$id" --kind codex --install --source . --timeout 20m < task.txt
sandbox agent "$id" --kind claude --write --timeout 20m < follow-up.txt
```

`--source` uses the [Git sync rules](sandbox-guest.md#incremental-project-uploads).
Omit it to reuse the guest project. The default directory is `/tmp/project`.
Choose a different absolute guest directory with `--workdir`. Only the prompt
travels on stdin. Output streams directly and the exit status comes from the
agent. Sync and execution have separate timeouts bounded by the lease.
The guest stays available for inspection and artifact retrieval.

- [Codex](https://developers.openai.com/codex/noninteractive/) runs with
  `codex exec` in read-only mode. `--write` requests workspace writes.
  Sync omits Git metadata, so this invocation allows a non-Git directory.
- [Claude Code](https://code.claude.com/docs/en/headless) runs in print mode
  with Read, Glob and Grep. `--write` adds Edit and Write. MCP tools are disabled.
- Other names select a trusted executable at `/usr/local/lib/mnemosyne/agents/NAME`
  in the guest. The wrapper receives stdin in the working directory and defines
  its own permissions. The install and write options apply only to the two built-in CLIs.

Without `--install`, supply a preinstalled CLI on PATH or in `~/.local/bin`.
With the flag, a missing CLI is installed under the guest user's `~/.local`
using npm (`@openai/codex` or `@anthropic-ai/claude-code`). A Debian guest
without npm needs apt, passwordless sudo and outbound access. Installation
shares the command timeout. Use a prepared image to pin tool versions.
