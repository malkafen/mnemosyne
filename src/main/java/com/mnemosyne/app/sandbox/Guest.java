package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Runs OpenSSH through a trusted hypervisor, pinning each guest key by sandbox ID. */
public record Guest(
    String host,
    int port,
    String user,
    String key,
    String guestKey,
    String ip,
    String id,
    Path stateDir,
    String socket) {

  /** Set socket to null to forward SSH through the hypervisor to the guest on port 22. */
  public Guest {
    GuestSsh.validateSocket(socket, id);
    boolean local = socket != null && host == null;
    if (!local) GuestSsh.validateHost(host, port, user);
    GuestSsh.validateIdentity(id, ip);
    stateDir = stateDir.toAbsolutePath().normalize();
    GuestSsh.validatePaths(local ? socket : key, guestKey, stateDir);
  }

  Path pin() {
    return stateDir.resolve(id + ".known_hosts");
  }

  /**
   * Accepts the initial guest key and waits for successful cloud-init and the expected guest ID.
   */
  public void awaitReady(Duration timeout) throws Exception {
    awaitReady(
        timeout,
        file -> {
          var probe = ssh(file);
          probe.add(readinessCheck());
          return probe;
        });
  }

  void awaitReady(Duration timeout, Function<Path, List<String>> probe) throws Exception {
    Files.createDirectories(
        stateDir,
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    checkState();
    if (Files.exists(pin(), LinkOption.NOFOLLOW_LINKS)) {
      requirePin();
      GuestProcess.PROBE.waitForProbe(probe.apply(pin()), timeout);
      return;
    }
    Path provisional = Files.createTempFile(stateDir, id + "-", ".pending");
    try (var channel = PendingPins.open(provisional);
        var lock = channel.lock()) {
      GuestProcess.PROBE.waitForProbe(probe.apply(provisional), timeout);
      if (Files.size(provisional) == 0)
        throw new IOException("SSH did not save the guest host key");
      publishPin(provisional);
    } finally {
      Files.deleteIfExists(provisional);
    }
  }

  private void publishPin(Path provisional) throws IOException {
    try {
      Files.createLink(pin(), provisional);
    } catch (FileAlreadyExistsException concurrentWait) {
      requirePin();
      if (Files.mismatch(pin(), provisional) != -1)
        throw new IOException("Received a conflicting SSH host key for " + id);
    }
  }

  private void checkState() throws IOException {
    if (Files.isSymbolicLink(stateDir) || Files.isSymbolicLink(pin())) {
      throw new IOException("Unsafe sandbox SSH state directory or pin");
    }
  }

  private String readinessCheck() {
    return "cloud-init status --wait >/dev/null && " + identityCheck();
  }

  List<String> pinnedReadinessProbe() throws IOException {
    requirePin();
    var probe = ssh(pin());
    probe.add(readinessCheck());
    return probe;
  }

  List<String> restoreProbe() throws IOException {
    requirePin();
    var probe = ssh(pin());
    probe.add(readinessCheck() + " && " + GuestProcess.SET_CLOCK);
    return probe;
  }

  /**
   * Streams stdin, stdout and stderr, preserving the command's argument boundaries and exit code.
   */
  public int exec(List<String> argv, Duration timeout) throws Exception {
    return GuestProcess.STREAM.run(pinnedCommand(argv), timeout);
  }

  List<String> pinnedCommand(List<String> argv) throws IOException {
    requirePin();
    var command = ssh(pin());
    command.add(remoteCommand(argv));
    return command;
  }

  String remoteCommand(List<String> argv) {
    if (argv.isEmpty() || argv.get(0).isEmpty())
      throw new IllegalArgumentException("Missing guest command");
    return identityCheck()
        + " || exit 125; exec "
        + argv.stream()
            .map(a -> "'" + a.replace("'", "'\\''") + "'")
            .collect(Collectors.joining(" "));
  }

  private String identityCheck() {
    return "test \"$(cat /etc/mnemosyne-id)\" = '" + id + "'";
  }

  /** Recursively uploads a local file or directory to a path on the pinned guest with scp. */
  public int copy(String source, String destination, Duration timeout) throws Exception {
    var command = upload(source, destination);
    requirePin();
    verifyUpload(Path.of(source));
    return GuestProcess.STREAM.run(command, timeout);
  }

  static void verifyUpload(Path source) throws IOException {
    // Recursive scp follows symlinks, including links pointing outside the requested tree.
    try (var files = Files.walk(source)) {
      if (files.anyMatch(
          p ->
              !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                  && !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))) {
        throw new IOException("Copy only regular files and directories without symlinks");
      }
    }
  }

  List<String> upload(String source, String destination) {
    if (source.isBlank() || destination.isBlank())
      throw new IllegalArgumentException("Missing copy source or destination");
    var command = new ArrayList<>(List.of("scp", "-r", "-B"));
    command.addAll(GuestSsh.options(this, pin()));
    command.add("--");
    command.add(Path.of(source).toAbsolutePath().toString());
    command.add("admin@" + ip + ":" + destination);
    return command;
  }

  void requirePin() throws IOException {
    checkState();
    if (!Files.isRegularFile(pin(), LinkOption.NOFOLLOW_LINKS) || Files.size(pin()) == 0) {
      throw new IOException(
          "Missing guest SSH host key for " + id + "; check the sandbox state directory");
    }
  }

  /** Removes this sandbox's pin and provisional keys abandoned by interrupted probes. */
  public void forget() throws IOException {
    checkState();
    Files.deleteIfExists(pin());
    PendingPins.cleanup(stateDir, id);
  }

  List<String> ssh(Path file) {
    var command = new ArrayList<>(List.of("ssh", "-T"));
    command.addAll(GuestSsh.options(this, file));
    command.add("admin@" + ip);
    return command;
  }
}
