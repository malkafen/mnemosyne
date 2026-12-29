package com.mnemosyne.app.sandbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.mnemosyne.app.utils.Sha256Util;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

record ProjectSync(Path source, Path destination) {
  ProjectSync {
    if (source.toString().isBlank() || !Files.isDirectory(source.normalize(), NOFOLLOW_LINKS))
      throw new IllegalArgumentException("SOURCE must be a Git working directory");
    if (!destination.isAbsolute()
        || destination.getNameCount() == 0
        || !destination.normalize().equals(destination))
      throw new IllegalArgumentException("Use ID:/absolute/guest/path without . or ..");
  }

  record FileInfo(String path, long size, String digest, boolean executable) {}

  record Result(int uploaded, String base) {}

  Result run(Guest guest, Duration timeout) throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    Path root = source.toRealPath();
    var receiver =
        guest.pinnedCommand(
            List.of("python3", "-I", "-c", receiverScript(), destination.toString()));
    var files = files(root, deadline);
    int uploaded = runProcess(receiver, deadline, p -> upload(root, files, p));
    return new Result(uploaded, base(guest.id(), files));
  }

  String base(String id, List<FileInfo> files) {
    var sorted = files.stream().sorted(Comparator.comparing(FileInfo::path)).toList();
    return Sha256Util.sha256Hex(SandboxCli.json(List.of(id, destination.toString(), sorted)));
  }

  static List<FileInfo> files(Path root, long deadline) throws Exception {
    var git =
        List.of(
            "git",
            "-C",
            root.toString(),
            "-c",
            "core.fsmonitor=false",
            "ls-files",
            "-z",
            "--cached",
            "--others",
            "--exclude-standard",
            "--deduplicate");
    return runProcess(git, deadline, p -> manifest(root, p.getInputStream()));
  }

  private static String receiverScript() throws IOException {
    try (var stream = ProjectSync.class.getResourceAsStream("/sandbox-sync.py")) {
      if (stream == null) throw new IOException("Missing sandbox sync receiver");
      return new String(stream.readAllBytes(), UTF_8);
    }
  }

  private static List<FileInfo> manifest(Path root, InputStream input) throws Exception {
    var names = UTF_8.newDecoder().decode(ByteBuffer.wrap(input.readAllBytes())).toString();
    var files = new ArrayList<FileInfo>();
    var digest = MessageDigest.getInstance("SHA-256");
    for (String name : names.split("\0")) {
      if (name.isEmpty()) continue;
      var relative = Path.of(name);
      if (relative.isAbsolute()
          || !relative.normalize().equals(relative)
          || relative.startsWith("..")) throw new IOException("Invalid Git path");
      var file = root.resolve(relative);
      if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.equals(file.toRealPath())) continue;
      try (var stream = new DigestInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), digest)) {
        long size = stream.transferTo(OutputStream.nullOutputStream());
        files.add(
            new FileInfo(
                name, size, HexFormat.of().formatHex(digest.digest()), Files.isExecutable(file)));
      }
    }
    return files;
  }

  private static int upload(Path root, List<FileInfo> files, Process process) throws IOException {
    try (var out = process.getOutputStream();
        var in = process.getInputStream()) {
      out.write((SandboxCli.json(files) + "\n").getBytes(UTF_8));
      out.flush();
      // The guest can request a subset of the manifest, never a local path of its own.
      var wanted = in.readNBytes(files.size() + 1);
      if (wanted.length != files.size() + 1 || wanted[files.size()] != '\n')
        throw new IOException("Incomplete sync response");
      int uploaded = 0;
      for (int i = 0; i < files.size(); i++) {
        if (wanted[i] == '0') continue;
        if (wanted[i] != '1') throw new IOException("Invalid sync response");
        var file = files.get(i);
        uploadFile(root, file, out);
        uploaded++;
      }
      return uploaded;
    }
  }

  private static void uploadFile(Path root, FileInfo file, OutputStream out) throws IOException {
    var path = root.resolve(file.path());
    if (!path.equals(path.toRealPath())) throw new IOException("SOURCE changed during sync");
    try (var content = Files.newInputStream(path, NOFOLLOW_LINKS)) {
      if (content.transferTo(out) != file.size())
        throw new IOException("SOURCE changed during sync");
    }
  }

  private interface Exchange<T> {
    T run(Process process) throws Exception;
  }

  private static <T> T runProcess(List<String> argv, long deadline, Exchange<T> exchange)
      throws Exception {
    if (deadline - System.nanoTime() <= 0) throw new TimeoutException("Sync timed out");
    var process = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    var result = new FutureTask<>(() -> exchange.run(process));
    try {
      var thread = new Thread(result, "sandbox-sync");
      thread.setDaemon(true);
      thread.start();
      var value = result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
        throw new TimeoutException("Sync timed out");
      if (process.exitValue() != 0)
        throw new IOException(argv.get(0) + " failed (exit " + process.exitValue() + ")");
      return value;
    } catch (ExecutionException failure) {
      throw new IOException("Sync failed: " + failure.getCause().getMessage(), failure.getCause());
    } catch (TimeoutException timeout) {
      throw new TimeoutException("Sync timed out");
    } finally {
      result.cancel(true);
      GuestProcess.stop(process);
    }
  }
}
