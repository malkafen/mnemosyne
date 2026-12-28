package com.mnemosyne.app.sandbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

record ProjectPatch(ProjectSync sync, String id, Path target, String base, long limit) {
  static ProjectPatch parse(Path source, String workspace, Path output, String base, long limit)
      throws IOException {
    int colon = workspace.indexOf(':');
    if (colon < 1) throw new IllegalArgumentException("Use ID:/absolute/guest/path");
    String id = workspace.substring(0, colon);
    Lease.uuid(id);
    var sync = new ProjectSync(source, Path.of(workspace.substring(colon + 1)));
    if (!base.matches("[a-f0-9]{64}"))
      throw new IllegalArgumentException("Use --base with the digest returned by sync");
    if (limit < 1) throw new IllegalArgumentException("--max-bytes must be positive");
    Path target = output.toAbsolutePath().normalize();
    for (Path component : target)
      if (component.toString().equalsIgnoreCase(".git"))
        throw new IllegalArgumentException("Choose a PATCH file outside .git");
    if (Files.exists(target, NOFOLLOW_LINKS))
      throw new IllegalArgumentException("Choose a new file for PATCH");
    if (!Files.isDirectory(target.getParent())
        || !target.getParent().toRealPath().equals(target.getParent()))
      throw new IllegalArgumentException("Choose an existing parent directory without symlinks");
    return new ProjectPatch(sync, id, target, base, limit);
  }

  long write(Guest guest, Duration timeout) throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    Path source = sync.source().toRealPath();
    var files = ProjectSync.files(source, deadline);
    if (!base.equals(sync.base(id, files)))
      throw new IllegalArgumentException("SOURCE, sandbox ID or guest path differs from --base");
    Path stage = Files.createTempDirectory(target.getParent(), ".mnemosyne-patch-");
    try {
      copySource(source, files, Files.createDirectory(stage.resolve("a")), deadline);
      Path workspace = stage.resolve("b");
      var pull = new GuestPull(id, sync.destination().toString(), workspace, limit);
      pull.download(guest, remaining(deadline), true);
      filterIgnored(stage, source, workspace, deadline);
      matchObjectFormat(stage, source, deadline);
      Path patch = diff(stage, deadline);
      long bytes = Files.size(patch);
      Files.createLink(target, patch);
      return bytes;
    } finally {
      try (var paths = Files.walk(stage)) {
        for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
      }
    }
  }

  private void copySource(Path source, List<ProjectSync.FileInfo> files, Path root, long deadline)
      throws Exception {
    long available = limit;
    var digest = MessageDigest.getInstance("SHA-256");
    for (var file : files) {
      remaining(deadline);
      if (file.size() > available) throw new IOException("SOURCE exceeds --max-bytes");
      available -= file.size();
      Path original = source.resolve(file.path());
      if (!original.equals(original.toRealPath()))
        throw new IOException("SOURCE changed during patch");
      Path copy = root.resolve(file.path());
      Files.createDirectories(copy.getParent());
      try (var input =
          new DigestInputStream(Files.newInputStream(original, NOFOLLOW_LINKS), digest)) {
        if (Files.copy(input, copy) != file.size()
            || !HexFormat.of().formatHex(digest.digest()).equals(file.digest()))
          throw new IOException("SOURCE changed during patch");
      }
      Files.setPosixFilePermissions(
          copy, PosixFilePermissions.fromString(file.executable() ? "rwx------" : "rw-------"));
    }
  }

  private static void filterIgnored(Path stage, Path source, Path workspace, long deadline)
      throws Exception {
    var candidates = new HashMap<String, Path>();
    try (var entries = Files.walk(workspace)) {
      for (Path file : entries.filter(Files::isRegularFile).toList()) {
        Path name = workspace.relativize(file);
        if (Files.isRegularFile(stage.resolve("a").resolve(name))) continue;
        // A leading colon would otherwise introduce a Git pathspec.
        candidates.put("./" + name, file);
      }
    }
    if (candidates.isEmpty()) return;
    Path input = stage.resolve("names");
    Path output = stage.resolve("ignored");
    Files.writeString(input, String.join("\0", candidates.keySet()) + "\0", UTF_8);
    var check =
        new ProcessBuilder("git", "-c", "core.fsmonitor=false", "check-ignore", "-z", "--stdin")
            .directory(source.toFile())
            .redirectInput(input.toFile())
            .redirectOutput(output.toFile());
    git(check, deadline, 1);
    for (String name : Files.readString(output, UTF_8).split("\0")) {
      if (name.isEmpty()) continue;
      Path file = candidates.remove(name);
      if (file == null) throw new IOException("Unexpected path from Git");
      Files.delete(file);
    }
  }

  private static void matchObjectFormat(Path stage, Path source, long deadline) throws Exception {
    var path = stage.resolve("format");
    var query =
        new ProcessBuilder("git", "rev-parse", "--show-object-format")
            .directory(source.toFile())
            .redirectOutput(path.toFile());
    git(query, deadline, 0);
    var format = Files.readString(path, UTF_8).strip();
    if (format.equals("sha1")) return;
    if (!format.equals("sha256")) throw new IOException("Unsupported Git object format");
    // Binary patches need full object IDs. Outside a repository, git diff uses SHA-1.
    var init = isolated(stage, "git", "init", "--quiet", "--template=", "--object-format=sha256");
    git(init, deadline, 0);
  }

  private static Path diff(Path stage, long deadline) throws Exception {
    Path patch =
        Files.createFile(
            stage.resolve("changes.patch"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    var diff =
        isolated(
                stage,
                "git",
                "diff",
                "--no-index",
                "--no-prefix",
                "--no-renames",
                "--binary",
                "--full-index",
                "--no-ext-diff",
                "--no-textconv",
                "--no-color",
                "--",
                "a",
                "b")
            .redirectOutput(patch.toFile());
    git(diff, deadline, 1);
    return patch;
  }

  private static ProcessBuilder isolated(Path stage, String... argv) {
    var builder = new ProcessBuilder(argv).directory(stage.toFile());
    var env = builder.environment();
    env.keySet().removeIf(name -> name.startsWith("GIT_"));
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_CONFIG_GLOBAL", "/dev/null");
    env.put("GIT_CEILING_DIRECTORIES", stage.getParent().toString());
    return builder;
  }

  private static void git(ProcessBuilder builder, long deadline, int maxExitCode) throws Exception {
    var process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
    try {
      process.getOutputStream().close();
      if (!process.waitFor(remaining(deadline).toNanos(), TimeUnit.NANOSECONDS))
        throw new TimeoutException("Patch timed out");
      // Exit 1 reports differences for diff or no matching paths for check-ignore.
      if (process.exitValue() > maxExitCode)
        throw new IOException("Git failed (exit " + process.exitValue() + ")");
    } finally {
      GuestProcess.stop(process);
    }
  }

  private static Duration remaining(long deadline) throws TimeoutException {
    long left = deadline - System.nanoTime();
    if (left <= 0) throw new TimeoutException("Patch timed out");
    return Duration.ofNanos(left);
  }
}
