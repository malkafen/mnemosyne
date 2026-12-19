package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
    Path stateDir) {

  public Guest {
    if (!host.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*")
        || !user.matches("[a-zA-Z0-9_][a-zA-Z0-9_.-]*")
        || port < 1
        || port > 65535) {
      throw new IllegalArgumentException("Invalid SSH host, user or port");
    }
    if (!id.matches("sb-[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid sandbox ID");
    if (!ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
        || java.util.Arrays.stream(ip.split("\\."))
            .anyMatch(o -> Integer.parseInt(o) > 255 || (o.startsWith("0") && o.length() > 1))) {
      throw new IllegalArgumentException("Invalid guest IPv4 address");
    }
    stateDir = stateDir.toAbsolutePath().normalize();
    // OpenSSH expands tokens in configuration options and invokes ProxyCommand via a shell.
    for (String path : List.of(key, guestKey, stateDir.toString())) {
      if (!path.matches("/[a-zA-Z0-9_./+-]+"))
        throw new IllegalArgumentException("Use an absolute SSH path with simple characters");
    }
  }

  private Path pin() {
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
          probe.add("cloud-init status --wait >/dev/null && " + identityCheck());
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
      waitForProbe(probe.apply(pin()), timeout);
      return;
    }
    Path provisional = Files.createTempFile(stateDir, id + "-", ".pending");
    try {
      waitForProbe(probe.apply(provisional), timeout);
      if (Files.size(provisional) == 0)
        throw new IOException("SSH did not save the guest host key");
      // Publish only after the ID check. A concurrent probe must never replace a verified pin.
      Files.createLink(pin(), provisional);
    } finally {
      Files.deleteIfExists(provisional);
    }
  }

  private void checkState() throws IOException {
    if (Files.isSymbolicLink(stateDir) || Files.isSymbolicLink(pin())) {
      throw new IOException("Unsafe sandbox SSH state directory or pin");
    }
  }

  static void waitForProbe(List<String> probe, Duration timeout) throws Exception {
    long start = System.nanoTime();
    long budget = timeout.toNanos();
    while (true) {
      long left = budget - (System.nanoTime() - start);
      if (left <= 0) throw new TimeoutException("SSH not ready before deadline");
      int status = run(probe, Duration.ofNanos(left), false);
      if (status == 0) return;
      if (status != 255)
        throw new IOException("Guest cloud-init or sandbox ID check failed (exit " + status + ")");
      TimeUnit.NANOSECONDS.sleep(Math.min(500_000_000L, budget - (System.nanoTime() - start)));
    }
  }

  /**
   * Streams stdin, stdout and stderr, preserving the command's argument boundaries and exit code.
   */
  public int exec(List<String> argv, Duration timeout) throws Exception {
    var command = ssh(pin());
    command.add(remoteCommand(argv));
    requirePin();
    return run(command, timeout, true);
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
    return run(command, timeout, true);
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
    command.addAll(options(pin()));
    command.add("--");
    command.add(Path.of(source).toAbsolutePath().toString());
    command.add("admin@" + ip + ":" + destination);
    return command;
  }

  private void requirePin() throws IOException {
    checkState();
    if (!Files.isRegularFile(pin(), LinkOption.NOFOLLOW_LINKS) || Files.size(pin()) == 0) {
      throw new IOException(
          "Missing guest SSH host key for " + id + "; check the sandbox state directory");
    }
  }

  /** Removes only this sandbox's SSH host key file. */
  public void forget() throws IOException {
    checkState();
    Files.deleteIfExists(pin());
  }

  List<String> ssh(Path file) {
    var command = new ArrayList<>(List.of("ssh", "-T"));
    command.addAll(options(file));
    command.add("admin@" + ip);
    return command;
  }

  private List<String> options(Path file) {
    String proxy =
        "ssh -F /dev/null -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes"
            + " -o ConnectTimeout=5 -o LogLevel=ERROR -i "
            + key
            + " -p "
            + port
            + " -W "
            + ip
            + ":22 "
            + user
            + "@"
            + host;
    return List.of(
        "-F",
        "/dev/null",
        "-i",
        guestKey,
        "-oBatchMode=yes",
        "-oIdentitiesOnly=yes",
        "-oConnectTimeout=5",
        "-oLogLevel=ERROR",
        "-oGlobalKnownHostsFile=/dev/null",
        "-oUserKnownHostsFile=" + file,
        "-oHostKeyAlias=" + id,
        "-oStrictHostKeyChecking=" + (file.equals(pin()) ? "yes" : "accept-new"),
        "-oProxyCommand=" + proxy);
  }

  static int run(List<String> command, Duration timeout, boolean stream) throws Exception {
    long nanos = timeout.toNanos();
    if (nanos <= 0) throw new TimeoutException("Guest command deadline expired");
    var builder = new ProcessBuilder(command);
    if (stream) builder.inheritIO();
    else
      builder
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .redirectError(ProcessBuilder.Redirect.DISCARD);
    Process process = builder.start();
    try {
      if (!stream) process.getOutputStream().close();
      if (!process.waitFor(nanos, TimeUnit.NANOSECONDS))
        throw new TimeoutException("Guest command timed out");
      return process.exitValue();
    } finally {
      if (process.isAlive()) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        process.waitFor(1, TimeUnit.SECONDS);
      }
    }
  }
}
