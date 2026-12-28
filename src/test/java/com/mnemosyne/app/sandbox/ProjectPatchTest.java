package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class ProjectPatchTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(6);
  private static final String ID = SandboxCliTest.L.id();
  @TempDir Path temp;
  private Path source;
  private Path remote;
  private Path patch;
  private Guest guest;

  @BeforeEach
  void setUp() throws Exception {
    source = Files.createDirectory(temp.resolve("source")).toRealPath();
    remote = temp.toRealPath().resolve("guest project");
    patch = temp.resolve("changes.patch");
    guest = mock(Guest.class);
    when(guest.id()).thenReturn(ID);
    when(guest.pinnedCommand(anyList())).thenAnswer(call -> call.getArgument(0));
    git("init", "-q");
  }

  private void git(String... args) throws Exception {
    var command = new ArrayList<>(List.of("git", "-C", source.toString()));
    command.addAll(List.of(args));
    assertThat(new ProcessBuilder(command).inheritIO().start().waitFor()).isZero();
  }

  private String sync() throws Exception {
    return new ProjectSync(source, remote).run(guest, TIMEOUT).base();
  }

  private ProjectPatch request(String base, long bytes) throws Exception {
    return ProjectPatch.parse(source, ID + ":" + remote, patch, base, bytes);
  }

  @Test
  void exportsReviewableChangesWithoutApplyingOrChangingTheIndex() throws Exception {
    Path script = Files.writeString(source.resolve("script"), "old\n");
    Files.writeString(source.resolve("gone"), "remove\n");
    Files.writeString(source.resolve("tracked.log"), "tracked\n");
    git("add", ".");
    Files.writeString(source.resolve(".gitignore"), "*.log\n.env\n");
    Files.writeString(script, "local edit\n");
    Path untracked = Files.writeString(source.resolve("local untracked"), "original\n");
    String base = sync();
    Files.writeString(remote.resolve("script"), "guest edit\n");
    assertThat(remote.resolve("script").toFile().setExecutable(true)).isTrue();
    Files.writeString(remote.resolve("tracked.log"), "guest\n");
    Files.writeString(remote.resolve("local untracked"), "changed\n");
    Files.delete(remote.resolve("gone"));
    Files.writeString(remote.resolve("ignored.log"), "ignored\n");
    Files.writeString(remote.resolve(".env"), "ignored\n");
    Files.writeString(Files.createDirectory(remote.resolve(".git")).resolve("config"), "ignored\n");
    Path folder = Files.createDirectory(remote.resolve("src"));
    Files.writeString(folder.resolve("new file\n"), "added\n");
    Files.writeString(remote.resolve(":literal"), "added\n");
    byte[] bytes = new byte[8192];
    new Random(1).nextBytes(bytes);
    bytes[0] = 0;
    Files.write(remote.resolve("image.bin"), bytes);

    assertThat(request(base, 20000).write(guest, TIMEOUT)).isEqualTo(Files.size(patch));
    assertThat(Files.readString(patch))
        .contains(
            "GIT binary patch",
            "deleted file mode",
            "new mode 100755",
            "new file",
            "tracked.log",
            "local untracked",
            ":literal")
        .doesNotContain("ignored.log", ".git/config", "+ignored");
    git("apply", "--check", patch.toString());
    assertThat(script).hasContent("local edit\n");
    assertThat(untracked).hasContent("original\n");
    assertThat(source.resolve("image.bin")).doesNotExist();
    assertThat(source.resolve("gone")).exists();
    assertThat(sync()).isEqualTo(base);
  }

  @Test
  void exportsFromASubdirectoryUsingRunnerIgnoreRules() throws Exception {
    Path nested = Files.createDirectory(source.resolve("sub"));
    Files.writeString(source.resolve(".gitignore"), "sub/*.log\n");
    Files.writeString(nested.resolve("file"), "before\n");
    String base = new ProjectSync(nested, remote).run(guest, TIMEOUT).base();
    Files.writeString(remote.resolve("file"), "after\n");
    Files.writeString(remote.resolve("extra"), "ok\n");
    Files.writeString(remote.resolve("extra.log"), "excluded\n");
    var export = ProjectPatch.parse(nested, ID + ":" + remote, patch, base, 100);
    export.write(guest, TIMEOUT);
    assertThat(Files.readString(patch)).contains("extra", "+after").doesNotContain("extra.log");
    git("apply", "--check", "--directory=sub", patch.toString());
  }

  @Test
  void unchangedSourceProducesEmptyFileAndRefusesOverwrite() throws Exception {
    Files.writeString(source.resolve("item"), "data");
    String base = sync();
    var request = request(base, 4);
    assertThat(request.write(guest, TIMEOUT)).isZero();
    assertThat(patch).isEmptyFile();
    assertThatThrownBy(() -> request(base, 4)).hasMessageContaining("new file");
    Files.writeString(patch, "keep");
    assertThatThrownBy(() -> request.write(guest, TIMEOUT))
        .isInstanceOf(FileAlreadyExistsException.class);
    assertThat(patch).hasContent("keep");
  }

  @Test
  void bindsDigestToLocalEditsGuestPathAndIdBeforeDownloading() throws Exception {
    Path original = Files.writeString(source.resolve("item"), "initial");
    String base = sync();
    clearInvocations(guest);
    for (String workspace : List.of(ID + ":/other", "sb-" + "f".repeat(32) + ":" + remote)) {
      var other = ProjectPatch.parse(source, workspace, patch, base, 100);
      assertThatThrownBy(() -> other.write(guest, TIMEOUT)).hasMessageContaining("--base");
    }
    Files.writeString(original, "changed");
    assertThatThrownBy(() -> request(base, 100).write(guest, TIMEOUT))
        .hasMessageContaining("--base");
    verify(guest, never()).pinnedCommand(anyList());
    assertThat(patch).doesNotExist();
  }

  @Test
  void rejectsOversizeLocalOrGuestInputsAndGuestSymlinks() throws Exception {
    Files.writeString(source.resolve("item"), "data");
    String base = sync();
    assertThatThrownBy(() -> request(base, 3).write(guest, TIMEOUT))
        .hasMessageContaining("--max-bytes");
    Files.writeString(remote.resolve("item"), "larger");
    assertThatThrownBy(() -> request(base, 4).write(guest, TIMEOUT)).hasMessageContaining("limit");
    Files.createSymbolicLink(remote.resolve("link"), source);
    assertThatThrownBy(() -> request(base, 100).write(guest, TIMEOUT))
        .isInstanceOf(IOException.class);
    assertThat(patch).doesNotExist();
    try (var paths = Files.list(temp)) {
      assertThat(paths).containsExactlyInAnyOrder(source, remote);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"../outside", "/tmp/outside", ".git", ".GIT", "x\\y"})
  void rejectsUnsafeFramesEvenWhenGuestSenderMisbehaves(String name) throws Exception {
    var pull = GuestPull.parse(ID + ":/project", temp.resolve("tree"), 100);
    var frames = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(frames)) {
      for (var entry : List.of(".", name)) {
        out.writeShort(entry.length());
        out.writeLong(-1);
        out.writeBytes(entry);
      }
      out.writeShort(0);
    }
    var in = new DataInputStream(new ByteArrayInputStream(frames.toByteArray()));
    assertThatThrownBy(() -> pull.receive(in, pull.target(), true)).isInstanceOf(IOException.class);
    assertThat(temp.resolve("outside")).doesNotExist();
  }

  @Test
  void validatesArgumentsBeforeConnecting() throws Exception {
    String directory = source.toString();
    String target = ID + ":" + remote;
    String digest = "f".repeat(64);
    Path link = Files.createSymbolicLink(temp.resolve("link"), source);
    try (var services = mockConstruction(SandboxService.class)) {
      assertThat(SandboxCli.execute("patch", directory, target, patch.toString())).isEqualTo(2);
      assertThat(SandboxCli.execute("patch", directory, target, patch.toString(), "--base", "bad"))
          .isEqualTo(2);
      assertThat(
              SandboxCli.execute(
                  "patch",
                  directory,
                  target,
                  patch.toString(),
                  "--base",
                  digest,
                  "--max-bytes",
                  "0"))
          .isEqualTo(2);
      assertThat(
              SandboxCli.execute(
                  "patch", directory, target, link.resolve("out").toString(), "--base", digest))
          .isEqualTo(2);
      assertThat(
              SandboxCli.execute(
                  "patch", directory, ID + ":/a/../b", patch.toString(), "--base", digest))
          .isEqualTo(2);
      assertThat(services.constructed()).isEmpty();
    }
  }
}
