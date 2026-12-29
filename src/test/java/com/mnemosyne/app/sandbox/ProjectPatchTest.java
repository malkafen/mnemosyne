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

  @TempDir(factory = RealTempDir.class)
  Path temp;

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
    byte[] bytes = editGuestFiles();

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

    git("apply", patch.toString());
    assertThat(script).hasContent("guest edit\n").isExecutable();
    assertThat(untracked).hasContent("changed\n");
    assertThat(source.resolve("tracked.log")).hasContent("guest\n");
    assertThat(source.resolve("src/new file\n")).hasContent("added\n");
    assertThat(source.resolve(":literal")).hasContent("added\n");
    assertThat(source.resolve("image.bin")).hasBinaryContent(bytes);
    assertThat(source.resolve("gone")).doesNotExist();
    assertThat(source.resolve("ignored.log")).doesNotExist();
    assertThat(source.resolve(".env")).doesNotExist();
  }

  private byte[] editGuestFiles() throws IOException {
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
    return bytes;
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
    var sibling = Files.writeString(source.resolve("file"), "sibling\n");
    git("apply", "--check", "--directory=sub", patch.toString());
    git("apply", "--directory=sub", patch.toString());
    assertThat(nested.resolve("file")).hasContent("after\n");
    assertThat(nested.resolve("extra")).hasContent("ok\n");
    assertThat(nested.resolve("extra.log")).doesNotExist();
    assertThat(source.resolve("extra")).doesNotExist();
    assertThat(sibling).hasContent("sibling\n");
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

  @Test
  void rejectsFileAsWorkspaceRootBeforeReadingItsContents() throws Exception {
    var pull = GuestPull.parse(ID + ":/project", temp.resolve("tree"), 100);
    var data = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(data)) {
      out.writeShort(1);
      out.writeLong(20);
      out.writeBytes(".");
    }
    var in = new DataInputStream(new ByteArrayInputStream(data.toByteArray()));
    assertThatThrownBy(() -> pull.receive(in, pull.target(), true))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("directory");
    assertThat(pull.target()).doesNotExist();
  }

  @ParameterizedTest
  @ValueSource(ints = {2, 255})
  void rejectsInvalidExecutableFlags(int flag) throws Exception {
    var pull = GuestPull.parse(ID + ":/project", temp.resolve("tree"), 100);
    var data = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(data)) {
      out.writeShort(1);
      out.writeLong(-1);
      out.writeBytes(".");
      out.writeShort(4);
      out.writeLong(0);
      out.writeBytes("item");
      out.writeByte(flag);
      out.writeShort(0);
    }
    var in = new DataInputStream(new ByteArrayInputStream(data.toByteArray()));
    assertThatThrownBy(() -> pull.receive(in, pull.target(), true))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("executable");
    assertThat(pull.target().resolve("item")).doesNotExist();
  }

  @Test
  void rejectsGitMetadataAsPatchDestination() {
    patch = source.resolve(".git/changes.patch");
    assertThatThrownBy(() -> request("a".repeat(64), 100))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("PATCH");
  }

  @Test
  void failedAndTimedOutTransfersLeaveNoPartialFiles() throws Exception {
    String base = sync();
    var patchRequest = request(base, 100);
    when(guest.pinnedCommand(anyList()))
        .thenReturn(
            List.of(
                "sh",
                "-c",
                "printf '\\000\\001\\377\\377\\377\\377\\377\\377\\377\\377.\\000\\000'; exit 3"))
        .thenReturn(List.of("sh", "-c", "printf '\\000\\001\\377'"))
        .thenReturn(List.of("sleep", "30"));
    assertThatThrownBy(() -> patchRequest.write(guest, TIMEOUT)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> patchRequest.write(guest, TIMEOUT)).hasMessageContaining("Incomplete");
    assertThatThrownBy(() -> patchRequest.write(guest, Duration.ofMillis(300)))
        .isInstanceOf(java.util.concurrent.TimeoutException.class);
    try (var paths = Files.list(temp)) {
      assertThat(paths).containsExactlyInAnyOrder(source, remote);
    }
  }

  @Test
  void diffIncludesModeOnlyChangesAndEmptyFiles() throws Exception {
    var item = Files.writeString(source.resolve("script"), "unchanged\n");
    String base = sync();
    assertThat(remote.resolve("script").toFile().setExecutable(true)).isTrue();
    Files.createFile(remote.resolve("empty"));
    request(base, 100).write(guest, TIMEOUT);
    assertThat(Files.readString(patch)).contains("old mode 100644", "new mode 100755", "empty");
    git("apply", "--check", patch.toString());
    assertThat(Files.isExecutable(item)).isFalse();
  }

  @Test
  void handlesFileDirectoryReplacementsAndNestedIgnoreRulesWithoutTrustingGuestRules()
      throws Exception {
    Files.writeString(source.resolve("file"), "before\n");
    Files.writeString(Files.createDirectory(source.resolve("folder")).resolve("old"), "before\n");
    Files.writeString(
        Files.createDirectory(source.resolve("nested")).resolve(".gitignore"), "*.skip\n");
    String base = sync();
    Files.delete(remote.resolve("file"));
    Files.writeString(Files.createDirectory(remote.resolve("file")).resolve("child"), "after\n");
    Files.delete(remote.resolve("folder/old"));
    Files.delete(remote.resolve("folder"));
    Files.writeString(remote.resolve("folder"), "after\n");
    Files.writeString(remote.resolve("nested/.gitignore"), "included\n");
    Files.writeString(remote.resolve("nested/ignored.skip"), "private\n");
    Files.writeString(remote.resolve("nested/included"), "public\n");
    request(base, 100).write(guest, TIMEOUT);
    assertThat(Files.readString(patch))
        .contains("folder/old", "file/child", "nested/included", "+public")
        .doesNotContain("ignored.skip", "+private");
    git("apply", "--check", patch.toString());
  }

  @Test
  void refreshesBaseWhenModeChangesButNotWhenAFileBecomesTracked() throws Exception {
    var script = Files.writeString(source.resolve("script"), "unchanged\n");
    Files.writeString(source.resolve("also"), "data");
    String base = sync();
    git("add", "script");
    assertThat(sync()).isEqualTo(base);
    assertThat(script.toFile().setExecutable(true)).isTrue();
    assertThatThrownBy(() -> request(base, 100).write(guest, TIMEOUT))
        .hasMessageContaining("--base");
    assertThat(sync()).isNotEqualTo(base);
    assertThat(patch).doesNotExist();
  }
}
