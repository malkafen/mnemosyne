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
class ProjectPatchFailureTest {
  private static final String ID = SandboxCliTest.L.id();
  private static final Duration TIMEOUT = Duration.ofSeconds(6);
  @TempDir Path temp;
  private Path source;
  private Path remote;
  private Path output;
  private Path patch;
  private Guest guest;

  @BeforeEach
  void setUp() throws Exception {
    source = Files.createDirectory(temp.resolve("project")).toRealPath();
    remote = temp.toRealPath().resolve("workspace");
    output = Files.createDirectory(temp.resolve("output")).toRealPath();
    patch = output.resolve("review.patch");
    guest = mock(Guest.class);
    when(guest.id()).thenReturn(ID);
    when(guest.pinnedCommand(anyList())).thenAnswer(i -> i.getArgument(0));
    command("git", "init", "-q", source.toString());
  }

  private static void command(String... argv) throws Exception {
    assertThat(new ProcessBuilder(argv).inheritIO().start().waitFor()).isZero();
  }

  private ProjectPatch sync(long limit) throws Exception {
    String base = new ProjectSync(source, remote).run(guest, TIMEOUT).base();
    clearInvocations(guest);
    return ProjectPatch.parse(source, ID + ":" + remote, patch, base, limit);
  }

  @ParameterizedTest
  @ValueSource(strings = {"sameSize", "larger", "symlink"})
  void detectsSourceReplacementBetweenListingAndStaging(String change) throws Exception {
    var nested = Files.createDirectory(source.resolve("nested"));
    var item = Files.writeString(nested.resolve("item"), "before");
    var request = sync(100);
    var files = ProjectSync.files(source, System.nanoTime() + TIMEOUT.toNanos());
    switch (change) {
      case "sameSize" -> Files.writeString(item, "edited");
      case "larger" -> Files.writeString(item, "more data");
      case "symlink" -> {
        var moved = Files.move(nested, temp.resolve("outside"));
        Files.createSymbolicLink(nested, moved);
      }
    }

    try (var listing = mockStatic(ProjectSync.class)) {
      listing.when(() -> ProjectSync.files(eq(source), anyLong())).thenReturn(files);
      assertThatThrownBy(() -> request.write(guest, TIMEOUT))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("SOURCE changed during patch");
    }
    verify(guest, never()).pinnedCommand(anyList());
    assertThat(output).isEmptyDirectory();
    assertThat(remote.resolve("nested/item")).hasContent("before");
  }

  @Test
  void cleansUpWhenGitRejectsAGuestAdditionBeyondALocalSymlink() throws Exception {
    var outside = Files.createDirectory(temp.resolve("outside"));
    var protectedFile = Files.writeString(outside.resolve("item"), "local");
    Files.createSymbolicLink(source.resolve("linked"), outside);
    var request = sync(100);
    Files.writeString(Files.createDirectory(remote.resolve("linked")).resolve("item"), "guest");
    assertThatThrownBy(() -> request.write(guest, TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Git failed");
    assertThat(protectedFile).hasContent("local");
    assertThat(output).isEmptyDirectory();
  }

  @Test
  void deadlineIncludesGitIgnoreLookupAndLeavesNoTemporaryTree() throws Exception {
    var request = sync(100);
    Files.writeString(remote.resolve("added"), "guest");
    var excludes = temp.resolve("excludes");
    command("mkfifo", excludes.toString());
    // Make Git wait for its exclude file only after the source manifest has been read.
    doAnswer(
            i -> {
              command(
                  "git",
                  "-C",
                  source.toString(),
                  "config",
                  "--local",
                  "core.excludesFile",
                  excludes.toString());
              return i.getArgument(0);
            })
        .when(guest)
        .pinnedCommand(anyList());
    assertThatThrownBy(() -> request.write(guest, Duration.ofSeconds(2)))
        .isInstanceOf(TimeoutException.class)
        .hasMessage("Patch timed out");
    assertThat(output).isEmptyDirectory();
  }

  @Test
  void concurrentDestinationSymlinkCannotRedirectPublication() throws Exception {
    Files.writeString(source.resolve("item"), "local");
    var request = sync(100);
    Files.writeString(remote.resolve("item"), "guest");
    var existing = Files.writeString(temp.resolve("keep"), "original");
    Files.createSymbolicLink(patch, existing);
    assertThatThrownBy(() -> request.write(guest, TIMEOUT))
        .isInstanceOf(FileAlreadyExistsException.class);
    assertThat(existing).hasContent("original");
    assertThat(patch).isSymbolicLink();
    try (var entries = Files.list(output)) {
      assertThat(entries).containsExactly(patch);
    }
  }

  @Test
  void ignoredGuestFilesStillCountTowardsTheTransferLimit() throws Exception {
    Files.writeString(source.resolve(".gitignore"), "*.tmp\n");
    var request = sync(8);
    Files.writeString(remote.resolve("ignored.tmp"), "123");
    assertThatThrownBy(() -> request.write(guest, TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("limit");
    assertThat(output).isEmptyDirectory();
    Files.writeString(remote.resolve("ignored.tmp"), "12");
    assertThat(request.write(guest, TIMEOUT)).isZero();
    assertThat(patch).isEmptyFile();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "missing-colon",
        ":/workspace",
        "bad:/workspace",
        "sb-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:",
        "sb-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:/",
        "sb-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:relative"
      })
  void rejectsMalformedWorkspaceBeforeOpeningAService(String workspace) {
    try (var services = mockConstruction(SandboxService.class)) {
      assertThat(
              SandboxCli.execute(
                  "patch",
                  source.toString(),
                  workspace,
                  patch.toString(),
                  "--base",
                  "a".repeat(64)))
          .isEqualTo(2);
      assertThat(services.constructed()).isEmpty();
      assertThat(output).isEmptyDirectory();
    }
  }

  @Test
  void rejectsMissingParentsDanglingLinksAndNestedGitMetadata() throws Exception {
    var dangling = Files.createSymbolicLink(output.resolve("dangling"), temp.resolve("absent"));
    var git = Files.createDirectories(output.resolve("nested/.GiT/info"));
    for (var path : List.of(output.resolve("absent/file"), dangling, git.resolve("patch"))) {
      assertThatThrownBy(
              () -> ProjectPatch.parse(source, ID + ":" + remote, path, "b".repeat(64), 100))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(output.resolve("absent")).doesNotExist();
    assertThat(temp.resolve("absent")).doesNotExist();
    assertThat(Files.readSymbolicLink(dangling)).isEqualTo(temp.resolve("absent"));
    assertThat(git).isEmptyDirectory();
  }
}
