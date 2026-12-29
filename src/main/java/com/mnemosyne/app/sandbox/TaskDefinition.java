package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.mnemosyne.app.model.CpuMode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

final class TaskDefinition {
  public String name, os, cpuMode, environment, ttl, workspace;
  public Integer cpu, ram, disk;
  public List<String> setup = List.of(), run = List.of(), artifacts = List.of();
  public JsonNode keepOnFailure;

  static final Path PROJECT = Path.of("/tmp/project");

  static TaskDefinition load(Path file) throws IOException {
    var task = SandboxProfile.readYaml(file, TaskDefinition.class, "task");
    if (task.keepOnFailure != null && !task.keepOnFailure.isBoolean())
      throw new IllegalArgumentException("keepOnFailure must be true or false");
    if (task.run.isEmpty()) throw new IllegalArgumentException("run requires at least one command");
    validateCommands("setup", task.setup);
    validateCommands("run", task.run);
    if (task.artifacts.size() > 128)
      throw new IllegalArgumentException("Use at most 128 artifacts");
    for (String pattern : task.artifacts) validatePattern(pattern);
    if (task.environment != null) SandboxProfile.checkName("environment", task.environment);
    return task;
  }

  private static void validateCommands(String key, List<String> commands) {
    for (String command : commands) {
      if (command.isBlank() || command.indexOf(0) >= 0)
        throw new IllegalArgumentException(key + " requires nonempty shell commands");
    }
  }

  private static void validatePattern(String pattern) {
    if (pattern.isBlank()
        || pattern.length() > 512
        || pattern.startsWith("/")
        || pattern.contains("**")
        || pattern.contains("[")
        || pattern.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("Use relative artifacts with * or ? in the filename only");
    validateArtifactPath(Path.of(pattern));
  }

  private static void validateArtifactPath(Path path) {
    if (!path.equals(path.normalize())
        || path.startsWith("..")
        || (path.getParent() != null && path.getParent().toString().matches(".*[?*].*")))
      throw new IllegalArgumentException(
          "Use relative artifacts without . or .. or directory wildcards");
  }

  SandboxService.Request request(SandboxProfile profile) {
    if (profile.macos() != null && cpuMode != null)
      throw new IllegalArgumentException("Omit cpuMode for macos");
    var s = profile.resolve(os, cpu, ram, disk, ttl);
    var specs =
        new SandboxProfile.Specs(
            s.cpu(),
            s.ram(),
            s.disk(),
            s.ttl(),
            cpuMode == null ? s.cpuMode() : CpuMode.parse(cpuMode));
    return new SandboxService.Request(os, specs, 1, name);
  }

  ProjectSync sync(Path file) throws Exception {
    if (workspace == null) return null;
    Path root = file.toRealPath().getParent();
    var relative = Path.of(workspace);
    Path source = root.resolve(relative).normalize();
    if (workspace.isBlank()
        || relative.isAbsolute()
        || (!workspace.equals(".") && !relative.equals(relative.normalize()))
        || !source.startsWith(root)
        || !Files.isDirectory(source)
        || !source.equals(source.toRealPath()))
      throw new IllegalArgumentException(
          "workspace must be a directory under the task file's parent without symlinks");
    var check = List.of("git", "-C", source.toString(), "rev-parse", "--show-toplevel");
    if (GuestProcess.PROBE.run(check, Duration.ofSeconds(10)) != 0)
      throw new IllegalArgumentException("workspace must be a Git working directory");
    return new ProjectSync(source, PROJECT);
  }

  String environmentScript() throws IOException {
    if (SandboxEnvironment.NAMES.contains(environment))
      return SandboxEnvironment.load(environment).script();
    return "exec sh -e /usr/local/share/mnemosyne/environments/" + environment + ".sh";
  }
}
