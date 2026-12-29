package com.mnemosyne.app.sandbox;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

record GuestPull(String id, String source, Path target, long limit) {
  // Each frame has a UTF-8 path length and a signed file size (-1 for a directory).
  // Patch frames include the executable bit after each regular file name.
  // A zero path length commits the stream only after SSH also exits successfully.
  private static String senderScript() throws IOException {
    try (var stream = GuestPull.class.getResourceAsStream("/sandbox-pull.py")) {
      if (stream == null) throw new IOException("Missing sandbox pull sender");
      return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  static GuestPull parse(String source, Path destination, long limit) throws IOException {
    int colon = source.indexOf(':');
    if (colon < 1 || !source.substring(colon + 1).startsWith("/"))
      throw new IllegalArgumentException("Use ID:/absolute/guest/path");
    String id = source.substring(0, colon);
    Lease.uuid(id);
    var path = Path.of(source.substring(colon + 1));
    if (path.getFileName() == null || !path.equals(path.normalize()))
      throw new IllegalArgumentException("Use a guest path below / without . or ..");
    if (limit < 1) throw new IllegalArgumentException("--max-bytes must be positive");
    var target = destination.toAbsolutePath().normalize();
    if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS))
      target = target.resolve(path.getFileName());
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
      throw new IllegalArgumentException("Choose a new destination for pull");
    if (!Files.isDirectory(target.getParent())
        || !target.getParent().toRealPath().equals(target.getParent()))
      throw new IllegalArgumentException("Choose an existing parent directory without symlinks");
    return new GuestPull(id, path.toString(), target, limit);
  }

  void download(Guest guest, Duration timeout) throws Exception {
    download(guest, timeout, false);
  }

  void download(Guest guest, Duration timeout, boolean workspace) throws Exception {
    download(guest, timeout, workspace, List.of());
  }

  void download(Guest guest, Duration timeout, List<String> patterns) throws Exception {
    download(guest, timeout, false, patterns);
  }

  private void download(Guest guest, Duration timeout, boolean workspace, List<String> patterns)
      throws Exception {
    var argv =
        new ArrayList<>(
            List.of("python3", "-I", "-c", senderScript(), source, workspace ? "patch" : "pull"));
    argv.addAll(patterns);
    var command = guest.pinnedCommand(argv);
    Path stage = Files.createTempDirectory(target.getParent(), ".mnemosyne-pull-");
    try {
      Path root = stage.resolve("output");
      transfer(command, root, timeout, workspace);
      Files.move(root, target);
    } finally {
      try (var paths = Files.walk(stage)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
      }
    }
  }

  private void transfer(List<String> command, Path root, Duration timeout, boolean workspace)
      throws Exception {
    var process =
        new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    var worker =
        new FutureTask<Void>(
            () -> {
              try (var input =
                  new DataInputStream(new BufferedInputStream(process.getInputStream()))) {
                receive(input, root, workspace);
              }
              if (process.waitFor() != 0) throw new IOException("Guest download failed");
              return null;
            });
    Thread reader = new Thread(worker, "sandbox-pull");
    try {
      process.getOutputStream().close();
      reader.start();
      worker.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof EOFException)
        throw new IOException("Incomplete guest download", failure.getCause());
      throw new IOException(
          "Guest download failed: " + failure.getCause().getMessage(), failure.getCause());
    } catch (TimeoutException timeoutError) {
      throw new TimeoutException("Guest download timed out");
    } finally {
      GuestProcess.stop(process);
      reader.join();
    }
  }

  void receive(DataInputStream in, Path root) throws IOException {
    receive(in, root, false);
  }

  void receive(DataInputStream in, Path root, boolean workspace) throws IOException {
    long remaining = limit;
    int entries = 0;
    byte[] buffer = new byte[65536];
    for (int length; (length = in.readUnsignedShort()) != 0; ) {
      long size = in.readLong();
      entries++;
      validateHeader(length, size, entries, remaining, workspace);
      in.readFully(buffer, 0, length);
      String name =
          StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buffer, 0, length)).toString();
      Path path = entryPath(root, name, entries == 1, workspace);
      if (size == -1) {
        Files.createDirectory(
            path,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      } else {
        remaining -= size;
        boolean executable = workspace && readExecutable(in);
        save(in, path, size, buffer);
        if (executable)
          Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
      }
    }
    if (entries == 0 || in.read() != -1) throw new IOException("Invalid guest download");
  }

  private static void validateHeader(
      int length, long size, int entries, long remaining, boolean workspace) throws IOException {
    if (workspace && entries == 1 && size != -1)
      throw new IOException("Choose a guest project directory");
    if (entries > 10000 || size < -1 || size > remaining || length > 4096)
      throw new IOException("Invalid entry or pull limit exceeded");
  }

  private static Path entryPath(Path root, String name, boolean first, boolean workspace)
      throws IOException {
    var path = root.resolve(name).normalize();
    if (!path.startsWith(root)
        || (first ? !name.equals(".") : !root.relativize(path).toString().equals(name)))
      throw new IOException("Invalid guest path");
    if (workspace
        && (name.contains("\\") || path.getFileName().toString().equalsIgnoreCase(".git")))
      throw new IOException("Unsafe patch path");
    return path;
  }

  private static boolean readExecutable(DataInputStream input) throws IOException {
    return switch (input.readUnsignedByte()) {
      case 0 -> false;
      case 1 -> true;
      default -> throw new IOException("Invalid patch executable flag");
    };
  }

  private static void save(DataInputStream in, Path path, long size, byte[] buffer)
      throws IOException {
    var permissions =
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
    Files.createFile(path, permissions);
    try (var out =
        Files.newOutputStream(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      while (size > 0) {
        int n = (int) Math.min(buffer.length, size);
        in.readFully(buffer, 0, n);
        out.write(buffer, 0, n);
        size -= n;
      }
    }
  }
}
