# KVM sandboxes for AI agents and CI

Run a test in a fresh Linux VM on your own hardware. Mnemosyne boots a
QCOW2 overlay, waits for cloud-init and SSH, streams the test output and
returns the exit code. The base image stays ready for the next run.

[Build a test command in your browser](try.html) · [Set up a KVM lab](sandbox.md#operator-setup) · [Run VMs on a Mac](sandbox-macos.md)

![Mnemosyne — Linux VM management for humans and AI agents](mnemosyne-wide.png)

## Try the CLI

Explore the command line without credentials or a hypervisor.

```sh
docker run --rm ghcr.io/malkafen/mnemosyne:0.5.0 sandbox run --help
```

For a real test, [prepare a dedicated KVM lab](sandbox.md#operator-setup)
and configure the runner. Use the [profile example for v0.5.0](https://github.com/malkafen/mnemosyne/blob/v0.5.0/configs/sandbox.example.yml)
with the [release JAR](https://github.com/malkafen/mnemosyne/releases/tag/v0.5.0).
On the configured runner, choose an image from `capabilities` and supply
a self-contained test script.

```sh
sandbox() { java -jar mnemosyne-0.5.0.jar sandbox "$@"; }
sandbox capabilities
sandbox create --os debian-13 --ttl 30m --dry-run
sandbox run --os debian-13 --ttl 30m -- bash -s < test.sh
```

The preview checks the host without reserving a guest. The last command
creates one and removes it after the test. [Schedule expiry cleanup](sandbox.md#expiry)
for interrupted runs.

## AI agents

Install the [sandbox skill](https://github.com/malkafen/mnemosyne/tree/main/skills/mnemosyne-sandbox)
in your project with Node.js. Select your agent when prompted.

```sh
npx skills add malkafen/mnemosyne --skill mnemosyne-sandbox
```

Try “List the available images and maximum lease time from the runner
profile without contacting the hypervisor.”

The guides follow `main`. Check `sandbox --help` for commands in your build.

- [Connect an MCP client over stdio](sandbox-mcp.md)
- [Run Codex or Claude Code inside a guest](sandbox-agent.md)

## Sandbox guides

- [Set up a lab and manage disposable VMs](sandbox.md)
- [Choose images, IP ranges and quotas](sandbox-profile.md)
- [Run commands over SSH and copy files](sandbox-guest.md)
- [Build a project and collect artifacts with a YAML task](sandbox-task.md)
- [Prepare development tools in a guest](sandbox-environments.md)
- [Run a multi-VM lab with health checks](sandbox-lab.md)
- [Save and restore a checkpoint](sandbox-snapshots.md)
- [Check lease ownership and cleanup rules](sandbox-leases.md)

## Long-lived VMs

Use a separate YAML inventory for persistent VMs. Review `--plan` before
applying changes. Omitting a managed VM can delete it.

- [Configure an inventory](configuration.md)
- [Understand planning, adoption and reconciliation](how-it-works.md)
- [Customize cloud-init templates](cloud-init.md)
- [Add or grow disks](disks.md)
- [Read the plan and apply results](output.md)
