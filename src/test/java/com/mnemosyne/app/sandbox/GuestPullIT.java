package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuestPullIT {
  @TempDir Path dir;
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
}
