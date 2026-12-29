package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class ProjectSyncTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final String ID = "sb-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
  @TempDir Path temp;
  private Path source;
  private Path target;
  private Guest guest;

  @BeforeEach
  void setUp() throws Exception {
    source = Files.createDirectory(temp.resolve("project")).toRealPath();
    target = temp.toRealPath().resolve("guest's directory").resolve("nested folder");
    guest = mock(Guest.class);
    when(guest.id()).thenReturn(ID);
    when(guest.pinnedCommand(anyList())).thenAnswer(call -> call.getArgument(0));
    git("init", "-q");
  }

  private void git(String... args) throws Exception {
    var command = new java.util.ArrayList<>(List.of("git", "-C", source.toString()));
    command.addAll(List.of(args));
    assertThat(new ProcessBuilder(command).inheritIO().start().waitFor()).isZero();
  }

  @Test
  void updatesOnlyChangedRegularFilesAndLeavesUnrelatedGuestData() throws Exception {
    var tracked = Files.writeString(source.resolve("script"), "first");
    git("add", "script");
    Files.writeString(tracked, "local");
    Files.writeString(source.resolve(".gitignore"), "*.log\n.env\n");
    Files.writeString(source.resolve(".env"), "ignored");
    var nested = Files.createDirectory(source.resolve("nested"));
    Files.writeString(nested.resolve("ignored.log"), "ignored");
    Files.writeString(nested.resolve(".gitignore"), "/private\n");
    Files.writeString(nested.resolve("private"), "ignored");
    var unusual = "-a \n b '$HOME";
    byte[] data = new byte[150000];
    new java.util.Random(42).nextBytes(data);
    Files.write(nested.resolve(unusual), data);
    Files.createSymbolicLink(source.resolve("link"), temp);
    Files.createFile(source.resolve("empty"));
    assertThat(tracked.toFile().setExecutable(true)).isTrue();

    var sync = new ProjectSync(source, target);
    assertThat(sync.run(guest, TIMEOUT).uploaded()).isEqualTo(5);
    assertThat(target.resolve("script")).hasContent("local").isExecutable();
    assertThat(target.resolve("nested").resolve(unusual)).hasBinaryContent(data);
    assertThat(target.resolve("empty")).isEmptyFile();
    for (String name : List.of(".git", ".env", "nested/ignored.log", "nested/private", "link"))
      assertThat(target.resolve(name)).doesNotExist();

    var previous = Files.getLastModifiedTime(target.resolve("script"));
    var unrelated = Files.writeString(target.resolve("result"), "keep");
    Files.delete(source.resolve("empty"));
    assertThat(sync.run(guest, TIMEOUT).uploaded()).isZero();
    assertThat(Files.getLastModifiedTime(target.resolve("script"))).isEqualTo(previous);
    assertThat(unrelated).hasContent("keep");
    assertThat(target.resolve("empty")).isEmptyFile();

    Files.writeString(tracked, "equal");
    assertThat(sync.run(guest, TIMEOUT).uploaded()).isOne();
    assertThat(target.resolve("script")).hasContent("equal");
    assertThat(tracked.toFile().setExecutable(false)).isTrue();
    assertThat(sync.run(guest, TIMEOUT).uploaded()).isOne();
    assertThat(Files.isExecutable(target.resolve("script"))).isFalse();
  }

  @Test
  void syncsOnlySelectedSubtreeAndSkipsDeletedFilesAndSymlinkParents() throws Exception {
    var subdir = Files.createDirectory(source.resolve("sub"));
    var child = Files.createDirectory(subdir.resolve("dir"));
    Files.writeString(child.resolve("item"), "file");
    Files.writeString(source.resolve("sibling"), "other");
    Files.writeString(subdir.resolve("gone"), "removed");
    git("add", ".");
    Files.delete(subdir.resolve("gone"));
    var moved = Files.move(child, temp.resolve("outside"));
    Files.createSymbolicLink(child, moved);
    Files.writeString(subdir.resolve("new"), "included");
    assertThat(new ProjectSync(subdir, target).run(guest, TIMEOUT).uploaded()).isOne();
    assertThat(target).isDirectoryContaining("glob:**/new");
    assertThat(target.resolve("sibling")).doesNotExist();
    assertThat(target.resolve("dir")).doesNotExist();
    assertThat(target.resolve("gone")).doesNotExist();
  }

  @Test
  void rejectsSymlinkTargetsWithoutWritingOutside() throws Exception {
    var project = Files.createDirectory(source.resolve("src"));
    Files.writeString(project.resolve("file"), "new");
    var outside = Files.createDirectory(temp.resolve("outside"));
    var existing = Files.writeString(outside.resolve("file"), "keep");
    Files.createDirectories(target);
    Files.createSymbolicLink(target.resolve("src"), outside);
    assertThatThrownBy(() -> new ProjectSync(source, target).run(guest, TIMEOUT))
        .isInstanceOf(IOException.class);
    assertThat(existing).hasContent("keep");
  }

  @Test
  void requiresAnExistingPinAndChecksGuestIdentity() throws Exception {
    var real =
        new Guest(
            "hv.example.com", 22, "deploy", "/keys/hv", "/keys/guest", "192.0.2.1", ID, temp, null);
    assertThatThrownBy(() -> new ProjectSync(source, target).run(real, TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("host key");
    Files.writeString(temp.resolve(ID + ".known_hosts"), "pin");
    var command = real.pinnedCommand(List.of("python3", "-c", "pass"));
    assertThat(command).contains("-oStrictHostKeyChecking=yes", "-oHostKeyAlias=" + ID);
    assertThat(command.get(command.size() - 1)).contains("/etc/mnemosyne-id", ID, "exit 125");
  }

  @Test
  void leavesPreviousFileIntactOnTransferFailure() throws Exception {
    Files.writeString(source.resolve("item"), "first");
    Files.createDirectories(target);
    var original = Files.writeString(target.resolve("item"), "keep");
    when(guest.pinnedCommand(anyList()))
        .thenAnswer(
            call -> {
              List<String> command = call.getArgument(0);
              var wrapped =
                  new java.util.ArrayList<>(
                      List.of(
                          "sh", "-c", "read -r line; printf '%s\\n' \"$line\" | \"$@\"", "sync"));
              wrapped.addAll(command);
              return wrapped;
            });
    assertThatThrownBy(() -> new ProjectSync(source, target).run(guest, TIMEOUT))
        .isInstanceOf(IOException.class);
    assertThat(original).hasContent("keep");
    try (var paths = Files.list(target)) {
      assertThat(paths).containsExactly(original);
    }
  }

  @Test
  void stopsAnUnresponsiveReceiver() throws Exception {
    when(guest.pinnedCommand(anyList())).thenReturn(List.of("sleep", "10"));
    assertThatThrownBy(() -> new ProjectSync(source, target).run(guest, Duration.ofMillis(250)))
        .isInstanceOf(TimeoutException.class)
        .hasMessageContaining("Sync timed out");
  }

  @Test
  void rejectsAnInvalidGuestResponse() throws Exception {
    Files.writeString(source.resolve("file"), "content");
    when(guest.pinnedCommand(anyList()))
        .thenReturn(List.of("sh", "-c", "read -r line; printf 'x\\n'"));
    assertThatThrownBy(() -> new ProjectSync(source, target).run(guest, TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Invalid sync response");
  }

  @ParameterizedTest
  @ValueSource(strings = {"invalid", "bad:/dest", ID + ":path", ID + ":/tmp/../dest", ID + ":/"})
  void invalidTargetsDoNotConnect(String invalid) {
    try (var services = mockConstruction(SandboxService.class)) {
      assertThat(SandboxCli.execute("sync", source.toString(), invalid, "-f", SandboxCliTest.FILE))
          .isEqualTo(2);
      assertThat(services.constructed()).isEmpty();
    }
  }
}
