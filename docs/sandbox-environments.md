# Sandbox development environments

On a Debian 13 cloud image, choose a toolchain when provisioning a guest or
install one on an existing guest. The guest needs outbound package access,
working DNS and the standard sandbox account with passwordless sudo.

```bash
sandbox capabilities | jq .environments
sandbox create --os debian-13 --environment java-21 --timeout 10m
sandbox prepare "$id" --environment python --timeout 10m
sandbox run --os debian-13 --environment golang --timeout 10m -- go version
```

| Name | Installed in the guest |
| --- | --- |
| python | Python 3, pip, venv and build tools |
| java-21 | OpenJDK 21 and Maven |
| golang | Go and build tools |
| nodejs | Node.js, npm and build tools |
| docker | Docker engine, CLI and Compose. Run Docker commands with sudo. |
| android | Debian Android SDK tools, adb and a JDK. Supply any required platform images separately. |

The [recipes](../src/main/resources/sandbox-environments) also install Git and CA
certificates. Versions follow the guest's apt repositories. Setup runs once per
selected guest after SSH and cloud-init are ready. Logs go to stderr. Setup has
its own timeout bounded by the remaining lease. Preview validates the name and
skips installation. Omitting the option skips setup entirely.

A failed setup during `create` leaves the group available for inspection.
Use `prepare` to retry. With `run`, setup failure skips the command and follows
the usual cleanup and `--keep-on-failure` rules. Reset discards installed packages.
