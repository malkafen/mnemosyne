package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

record GuestForward(String id, int local, int remote) {
  private static final String LOOPBACK = "127.0.0.1";

  GuestForward {
    Lease.uuid(id);
    checkPort("--guest-port", remote);
    checkPort("--local-port", local);
  }

  private static void checkPort(String flag, int value) {
    if (value < 1 || value > 65535)
      throw new IllegalArgumentException(flag + " must be between 1 and 65535");
  }

  int run(Guest guest, Duration lifetime) throws Exception {
    long deadline = System.nanoTime() + lifetime.toNanos();
    // OpenSSH appends a random suffix when it creates the Unix socket. Keep the path short.
    Path dir =
        Files.createTempDirectory(
            Path.of("/tmp"),
            "mnem-forward-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    Path socket = dir.resolve("ssh");
    dir.toFile().deleteOnExit();
    socket.toFile().deleteOnExit();
    try {
      return serve(master(guest, socket), request(guest, socket), deadline);
    } finally {
      Files.deleteIfExists(socket);
      Files.deleteIfExists(dir);
    }
  }

  List<String> master(Guest guest, Path socket) throws IOException {
    var ssh = guest.pinnedCommand(List.of("sh", "-c", "printf " + id + "; cat >/dev/null"));
    ssh.addAll(
        1,
        List.of(
            "-M",
            "-S",
            socket.toString(),
            "-oControlPersist=no",
            "-oServerAliveInterval=10",
            "-oServerAliveCountMax=2"));
    return ssh;
  }

  List<String> request(Guest guest, Path socket) {
    // Never fall back to a new connection if the verified control master exits.
    return List.of(
        "ssh",
        "-F",
        "/dev/null",
        "-oBatchMode=yes",
        "-oProxyCommand=false",
        "-oExitOnForwardFailure=yes",
        "-S",
        socket.toString(),
        "-O",
        "forward",
        "-L",
        LOOPBACK + ":" + local + ":" + LOOPBACK + ":" + remote,
        "admin@" + guest.ip());
  }

  int serve(List<String> master, List<String> request, long deadline) throws Exception {
    try (var transport = new GuestTransport()) {
      var process =
          transport.start(
              new ProcessBuilder(master).redirectError(ProcessBuilder.Redirect.INHERIT));
      awaitIdentity(process, deadline);
      int status = GuestProcess.PROBE.run(request, Duration.ofNanos(remaining(deadline)));
      if (status != 0)
        throw new IOException(
            "Cannot forward --local-port " + local + " - check the port and SSH connection");
      if (!process.isAlive()) throw new IOException("Guest SSH disconnected before forwarding");
      long left = remaining(deadline);
      SandboxCli.print(
          Map.of(
              "id",
              id,
              "status",
              "forwarding",
              "host",
              LOOPBACK,
              "localPort",
              local,
              "guestPort",
              remote));
      if (process.waitFor(left, TimeUnit.NANOSECONDS))
        throw new IOException("Guest SSH disconnected during forwarding");
      return 0;
    }
  }

  private void awaitIdentity(Process process, long deadline) throws Exception {
    var stream = process.getInputStream();
    for (int i = 0; i < id.length(); i++) {
      while (stream.available() == 0) {
        long pause = Math.min(remaining(deadline), TimeUnit.MILLISECONDS.toNanos(20));
        if (process.waitFor(pause, TimeUnit.NANOSECONDS))
          throw new IOException(
              "Guest SSH or sandbox ID check failed (exit " + process.exitValue() + ")");
      }
      if (stream.read() != id.charAt(i))
        throw new IOException("Unexpected guest identity response");
    }
  }

  private static long remaining(long deadline) throws TimeoutException {
    long left = deadline - System.nanoTime();
    if (left <= 0) throw new TimeoutException("Port forwarding setup timed out");
    return left;
  }
}
