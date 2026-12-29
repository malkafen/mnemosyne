package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

enum GuestProcess {
  STREAM,
  SETUP,
  BATCH,
  PROBE,
  RESTORE;

  // Only sample the runner clock once SSH, cloud-init and sudo have finished starting.
  static final String SET_CLOCK =
      "sudo -n sh -c 'printf T && IFS= read -r epoch && date -u -s \"@$epoch\" >/dev/null'";

  void waitForProbe(List<String> probe, Duration timeout) throws Exception {
    long start = System.nanoTime();
    long budget = timeout.toNanos();
    while (true) {
      long left = budget - (System.nanoTime() - start);
      if (left <= 0) throw new TimeoutException("SSH not ready before deadline");
      int status = run(probe, Duration.ofNanos(left));
      if (status == 0) return;
      if (status != 255) {
        String checks =
            this == RESTORE
                ? "Guest readiness or clock sync"
                : "Guest cloud-init or sandbox ID check";
        throw new IOException(checks + " failed (exit " + status + ")");
      }
      TimeUnit.NANOSECONDS.sleep(Math.min(500_000_000L, budget - (System.nanoTime() - start)));
    }
  }

  int run(List<String> command, Duration timeout) throws Exception {
    long nanos = timeout.toNanos();
    if (nanos <= 0) throw new TimeoutException("Guest command deadline expired");
    long deadline = System.nanoTime() + nanos;
    var builder = processBuilder(command);
    try (var transport = new GuestTransport()) {
      Process process = transport.start(builder);
      if (this == PROBE || this == SETUP || this == BATCH) process.getOutputStream().close();
      if (this == RESTORE) sendTime(process, deadline);
      if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
        throw new TimeoutException("Guest command timed out");
      return process.exitValue();
    }
  }

  private ProcessBuilder processBuilder(List<String> command) {
    var builder = new ProcessBuilder(command);
    if (this == STREAM) builder.inheritIO();
    else if (this == SETUP)
      builder
          .redirectError(ProcessBuilder.Redirect.INHERIT)
          .redirectOutput(ProcessBuilder.Redirect.DISCARD);
    else if (this == BATCH)
      builder
          .redirectOutput(ProcessBuilder.Redirect.INHERIT)
          .redirectError(ProcessBuilder.Redirect.INHERIT);
    else builder.redirectError(ProcessBuilder.Redirect.DISCARD);
    if (this == PROBE) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
    return builder;
  }

  static void stop(Process process) throws InterruptedException {
    if (process.isAlive()) {
      var children = process.descendants().toList();
      children.forEach(ProcessHandle::destroyForcibly);
      // Give SSH a chance to reap its proxy before terminating the client.
      try {
        if (!children.isEmpty() && process.waitFor(100, TimeUnit.MILLISECONDS)) return;
      } finally {
        if (process.isAlive()) process.destroyForcibly();
      }
      process.waitFor(1, TimeUnit.SECONDS);
    }
  }

  private static void sendTime(Process process, long deadline) throws Exception {
    var input = process.getInputStream();
    while (input.available() == 0) {
      long left = deadline - System.nanoTime();
      if (left <= 0) throw new TimeoutException("Guest clock sync timed out");
      if (process.waitFor(
          Math.min(left, TimeUnit.MILLISECONDS.toNanos(20)), TimeUnit.NANOSECONDS)) {
        if (process.exitValue() != 0) return;
        throw new IOException("Guest did not request the time");
      }
    }
    if (deadline - System.nanoTime() <= 0) throw new TimeoutException("Guest clock sync timed out");
    if (input.read() != 'T') throw new IOException("Unexpected guest clock response");
    try (var output = process.getOutputStream()) {
      var now = Instant.now();
      String stamp = String.format(Locale.ROOT, "%d.%09d", now.getEpochSecond(), now.getNano());
      output.write((stamp + "\n").getBytes(StandardCharsets.US_ASCII));
    }
  }
}
