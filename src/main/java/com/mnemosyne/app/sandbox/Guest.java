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

  public Guest(
      String host,
      int port,
      String user,
      String key,
      String guestKey,
      String ip,
      String id,
      Path stateDir) {
    this(host, port, user, key, guestKey, ip, id, stateDir, null);
  }

  public Guest {
    if (socket != null
        && (!socket.matches("/[A-Za-z0-9_./-]+")
            || !socket.endsWith("/" + id + "/ssh.sock")
            || !socket.equals(Path.of(socket).normalize().toString())))
      throw new IllegalArgumentException("Invalid guest SSH socket");
    boolean local = socket != null && host == null;
    if (!local
        && (!host.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*")
            || !user.matches("[a-zA-Z0-9_][a-zA-Z0-9_.-]*")
            || port < 1
            || port > 65535)) {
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
    for (String path : List.of(local ? socket : key, guestKey, stateDir.toString())) {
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
    command.addAll(options(pin()));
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
    command.addAll(options(file));
    command.add("admin@" + ip);
    return command;
  }

  private int connectTimeout() {
    return socket == null ? 5 : 20;
  }

  private String proxy() {
    String relay = "/usr/bin/nc -U " + socket;
    if (host == null) return relay;
    String login = user + "@" + host;
    return "ssh -F /dev/null -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes"
        + " -o ConnectTimeout="
        + connectTimeout()
        + " -o LogLevel=ERROR -i "
        + key
        + " -p "
        + port
        + (socket == null ? " -W " + ip + ":22 " + login : " " + login + " " + relay);
  }

  private List<String> options(Path file) {
    return List.of(
        "-F",
        "/dev/null",
        "-i",
        guestKey,
        "-oBatchMode=yes",
        "-oIdentitiesOnly=yes",
        "-oConnectTimeout=" + connectTimeout(),
        "-oLogLevel=ERROR",
        "-oGlobalKnownHostsFile=/dev/null",
        "-oUserKnownHostsFile=" + file,
        "-oHostKeyAlias=" + id,
        "-oStrictHostKeyChecking=" + (file.equals(pin()) ? "yes" : "accept-new"),
        "-oProxyCommand=" + proxy());
  }
}
