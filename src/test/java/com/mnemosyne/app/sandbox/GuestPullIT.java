package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuestPullIT {
  @TempDir(factory = RealTempDir.class)
  Path dir;

  private static final String ID = SandboxCliTest.L.id();

  private Guest local() throws Exception {
    var guest = mock(Guest.class);
    when(guest.pinnedCommand(any())).thenAnswer(i -> i.getArgument(0));
    return guest;
  }

  @Test
  void downloadsBinaryFilesAndDirectoriesOnlyOnce() throws Exception {
    Path source = Files.createDirectory(dir.resolve("logs ' from guest"));
    var file = Files.write(source.resolve("report"), new byte[] {0, -1, 1, 10});
    Files.createDirectory(source.resolve("empty"));
    Path dest = Files.createDirectory(dir.resolve("downloads"));
    var request = GuestPull.parse(ID + ":" + source, dest, 4);
    request.download(local(), Duration.ofSeconds(5));
    var target = dest.resolve(source.getFileName());
    assertArrayEquals(Files.readAllBytes(file), Files.readAllBytes(target.resolve("report")));
    assertTrue(Files.isDirectory(target.resolve("empty")));
    assertThrows(IllegalArgumentException.class, () -> GuestPull.parse(ID + ":" + source, dest, 4));

    var other = dir.resolve("single");
    GuestPull.parse(ID + ":" + file, other, 4).download(local(), Duration.ofSeconds(5));
    assertArrayEquals(Files.readAllBytes(file), Files.readAllBytes(other));
  }

  @Test
  void refusesLinksAndTooMuchDataWithoutLeavingPartialFiles() throws Exception {
    var dest = Files.createDirectory(dir.resolve("downloads"));
    var logs = Files.createDirectory(dir.resolve("logs"));
    var log = Files.writeString(logs.resolve("log"), "abc");
    Files.writeString(logs.resolve("other"), "xyz");
    var request = GuestPull.parse(ID + ":" + logs, dest, 5);
    assertThrows(IOException.class, () -> request.download(local(), Duration.ofSeconds(5)));
    Files.createSymbolicLink(logs.resolve("link"), log);
    var link = GuestPull.parse(ID + ":" + logs, dest, 20);
    assertThrows(IOException.class, () -> link.download(local(), Duration.ofSeconds(5)));
    assertEquals(0, dest.toFile().list().length);
    var alias = Files.createSymbolicLink(dir.resolve("alias"), dest);
    assertThrows(
        IllegalArgumentException.class,
        () -> GuestPull.parse(ID + ":" + logs, alias.resolve("sub"), 10));
  }

  @Test
  void selectsTaskArtifactsOnceAndRejectsSymlinks() throws Exception {
    var source = Files.createDirectory(dir.resolve("project"));
    var build = Files.createDirectory(source.resolve("target"));
    var report = Files.createDirectory(build.resolve("reports"));
    Files.writeString(report.resolve("result"), "test");
    Files.writeString(build.resolve("app.jar"), "jar");
    Files.writeString(build.resolve("other"), "ignored");
    var target = dir.resolve("artifacts");
    var request = new GuestPull(ID, source.toString(), target, 7);
    request.download(
        local(),
        Duration.ofSeconds(5),
        List.of("target/*.jar", "target/reports", "target/reports/result", "target/missing"));
    assertEquals("test", Files.readString(target.resolve("target/reports/result")));
    assertEquals("jar", Files.readString(target.resolve("target/app.jar")));
    assertFalse(Files.exists(target.resolve("target/other")));
    Files.createSymbolicLink(source.resolve("link"), build);
    var invalid = new GuestPull(ID, source.toString(), dir.resolve("invalid"), 7);
    assertThrows(
        IOException.class,
        () -> invalid.download(local(), Duration.ofSeconds(5), List.of("link/*.jar")));
    assertFalse(Files.exists(invalid.target()));
  }
}
