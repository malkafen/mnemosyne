package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

record SessionExec(SandboxService service, List<String> command) {
  private static final int PARALLELISM = 8;

  int run(String session) throws Exception {
    var guests =
        service.list().stream()
            .map(SandboxStore.Entry::lease)
            .filter(l -> l.session().equals(session))
            .sorted(Comparator.comparing(Lease::id))
            .toList();
    if (guests.isEmpty())
      throw new IllegalArgumentException("No guests for --session in this profile");

    int limit = Math.min(64 * 1024, 4 * 1024 * 1024 / guests.size());
    var workers = Executors.newFixedThreadPool(Math.min(PARALLELISM, guests.size()));
    try {
      List<Callable<Result>> tasks = new ArrayList<>();
      for (var lease : guests) tasks.add(() -> execute(lease, limit));
      List<Result> results = new ArrayList<>();
      for (var future : workers.invokeAll(tasks)) results.add(future.get());
      SandboxCli.print(results);
      return results.stream().allMatch(r -> Integer.valueOf(0).equals(r.exitCode())) ? 0 : 1;
    } finally {
      workers.shutdownNow();
      if (!workers.awaitTermination(30, TimeUnit.SECONDS))
        throw new IllegalStateException("Session workers did not stop");
    }
  }

  private Result execute(Lease lease, int limit) throws InterruptedException {
    try {
      var argv = service.sessionGuest(lease).pinnedCommand(command);
      return capture(lease, argv, service.remaining(lease), limit);
    } catch (InterruptedException interrupted) {
      throw interrupted;
    } catch (Exception failure) {
      String message = Objects.toString(failure.getMessage(), failure.getClass().getSimpleName());
      return new Result(lease.id(), lease.name(), null, "", "", false, false, message);
    }
  }

  record Result(
      String id,
      String name,
      Integer exitCode,
      String stdout,
      String stderr,
      boolean stdoutTruncated,
      boolean stderrTruncated,
      String message) {}

  static Result capture(Lease lease, List<String> argv, Duration timeout, int limit)
      throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    var readers = Executors.newFixedThreadPool(2);
    try (var transport = new GuestTransport()) {
      var process = transport.start(new ProcessBuilder(argv));
      process.getOutputStream().close();
      var stdout = readers.submit(() -> read(process.getInputStream(), limit));
      var stderr = readers.submit(() -> read(process.getErrorStream(), limit));
      if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
        throw new TimeoutException("Guest command timed out");
      var out = stdout.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      var err = stderr.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      return new Result(
          lease.id(),
          lease.name(),
          process.exitValue(),
          out.text(),
          err.text(),
          out.truncated(),
          err.truncated(),
          null);
    } finally {
      readers.shutdownNow();
    }
  }

  private record Output(String text, boolean truncated) {}

  private static Output read(InputStream input, int limit) throws IOException {
    try (input) {
      byte[] bytes = input.readNBytes(limit);
      long discarded = input.transferTo(OutputStream.nullOutputStream());
      return new Output(new String(bytes, StandardCharsets.UTF_8), discarded > 0);
    }
  }
}
