package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** A bundled setup script run as the guest user after cloud-init. */
record SandboxEnvironment(String name, String script) {
  static final List<String> NAMES =
      List.of("python", "java-21", "golang", "nodejs", "docker", "android");

  static SandboxEnvironment load(String name) throws IOException {
    if (!NAMES.contains(name))
      throw new IllegalArgumentException(
          "--environment must be one of " + String.join(", ", NAMES));
    try (var input =
        SandboxEnvironment.class.getResourceAsStream("/sandbox-environments/" + name + ".sh")) {
      if (input == null) throw new IOException("Missing bundled environment " + name);
      return new SandboxEnvironment(name, new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  void install(SandboxService service, Lease lease) throws Exception {
    SandboxCli.event("preparing", lease);
    var argv = service.guest(lease).pinnedCommand(List.of("sh", "-ec", "exec >&2\n" + script));
    int code = GuestProcess.SETUP.run(argv, service.remaining(lease));
    if (code != 0)
      throw new IOException(
          "Environment " + name + " failed on " + lease.id() + " (exit " + code + ")");
  }
}
