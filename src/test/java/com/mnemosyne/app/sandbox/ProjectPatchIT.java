package com.mnemosyne.app.sandbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;

@Timeout(20)
class ProjectPatchIT {
  private static final String ID = SandboxCliTest.L.id();

  @TempDir(factory = RealTempDir.class)
  Path temp;

  @ParameterizedTest
  @ValueSource(strings = {"sha1", "sha256"})
  void cliExportsApplicableBinaryChangesUsingTheProjectsObjectFormat(String format)
      throws Exception {
    var source = Files.createDirectory(temp.resolve("source tree"));
    var guest = temp.resolve("guest");
    var patch = temp.resolve("changes.patch");
    git(source, "init", "-q", "--object-format=" + format);
    var data = Files.write(source.resolve("image.bin"), new byte[] {0, 1, 2, 3});
    Files.write(source.resolve("gone.bin"), new byte[] {0, 42, 0});
    git(source, "add", ".");
    var index = Files.readAllBytes(source.resolve(".git/index"));

    exportBinaryChanges(source, guest, patch);

    assertThat(data).hasBinaryContent(new byte[] {0, 1, 2, 3});
    assertThat(source.resolve("gone.bin")).exists();
    assertThat(source.resolve("new.bin")).doesNotExist();
    assertThat(source.resolve(".git/index")).hasBinaryContent(index);
    assertThat(Files.readString(patch))
        .contains("GIT binary patch", "gone.bin", "new.bin", "image.bin");
    git(source, "apply", "--check", patch.toString());
    git(source, "apply", patch.toString());
    assertThat(data).hasBinaryContent(Files.readAllBytes(guest.resolve("image.bin")));
    assertThat(source.resolve("new.bin"))
        .hasBinaryContent(Files.readAllBytes(guest.resolve("new.bin")));
    assertThat(source.resolve("gone.bin")).doesNotExist();

    git(source, "apply", "--reverse", patch.toString());
    assertThat(data).hasBinaryContent(new byte[] {0, 1, 2, 3});
    assertThat(source.resolve("gone.bin")).hasBinaryContent(new byte[] {0, 42, 0});
    assertThat(source.resolve("new.bin")).doesNotExist();
  }

  private static void exportBinaryChanges(Path source, Path guest, Path patch) throws Exception {
    var lease = lease();
    var connection = mock(Connect.class);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var stores =
            mockConstruction(
                SandboxStore.class,
                (store, context) -> when(store.runningGuest(ID)).thenReturn(lease));
        var guests =
            mockConstruction(
                Guest.class,
                (mock, context) -> {
                  when(mock.id()).thenReturn(ID);
                  when(mock.pinnedCommand(anyList())).thenAnswer(call -> call.getArgument(0));
                })) {
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenReturn(connection);
      String workspace = ID + ":" + guest;
      var sync = run("sync", source.toString(), workspace);
      assertThat(sync.path("status").asText()).isEqualTo("synced");
      assertThat(sync.path("uploaded").intValue()).isEqualTo(2);
      String base = sync.path("base").asText();
      assertThat(base).matches("[a-f0-9]{64}");
      Files.write(guest.resolve("image.bin"), new byte[] {0, 1, 2, 4});
      Files.delete(guest.resolve("gone.bin"));
      Files.write(guest.resolve("new.bin"), new byte[] {0, 10, 20});
      var result = run("patch", source.toString(), workspace, patch.toString(), "--base", base);
      assertThat(result.path("status").asText()).isEqualTo("exported");
      assertThat(result.path("bytes").longValue()).isPositive().isEqualTo(Files.size(patch));
      assertThat(result.path("path").asText()).isEqualTo(patch.toString());
      assertThat(stores.constructed()).hasSize(2);
      assertThat(guests.constructed()).hasSize(2);
      verify(connection, times(2)).close();
    }
  }

  private static void git(Path source, String... args) throws Exception {
    var argv = new ArrayList<>(List.of("git", "-C", source.toString()));
    argv.addAll(List.of(args));
    assertThat(new ProcessBuilder(argv).inheritIO().start().waitFor()).isZero();
  }

  private static JsonNode run(String... args) throws Exception {
    var command = new ArrayList<>(List.of("-f", SandboxCliTest.FILE));
    command.addAll(List.of(args));
    var bytes = new ByteArrayOutputStream();
    var stdout = System.out;
    try (var out = new PrintStream(bytes, true, UTF_8)) {
      System.setOut(out);
      assertThat(SandboxCli.execute(command.toArray(String[]::new))).isZero();
    } finally {
      System.setOut(stdout);
    }
    return new ObjectMapper().readTree(bytes.toByteArray());
  }

  private static Lease lease() {
    long now = Instant.now().getEpochSecond();
    return new Lease(
        ID,
        "ci",
        "job",
        "images",
        "lab-net",
        "debian-13",
        "192.0.2.10/24",
        1,
        1024,
        10,
        now,
        now + 300,
        null);
  }
}
