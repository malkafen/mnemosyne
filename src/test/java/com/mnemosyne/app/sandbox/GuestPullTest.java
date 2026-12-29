package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.nio.charset.MalformedInputException;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class GuestPullTest {
  @TempDir(factory = RealTempDir.class)
  Path dir;

  private static final String ID = SandboxCliTest.L.id();

  @ParameterizedTest
  @ValueSource(strings = {"../escape", "/tmp/escape", "a/../escape", ".", "./a"})
  void rejectsInvalidNamesFromGuest(String name) throws Exception {
    var request = GuestPull.parse(ID + ":/report", dir.resolve("out"), 4);
    var stream = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(stream)) {
      for (String path : List.of(".", name)) {
        out.writeShort(path.length());
        out.writeLong(-1);
        out.writeBytes(path);
      }
      out.writeShort(0);
    }
    var in = new DataInputStream(new ByteArrayInputStream(stream.toByteArray()));
    assertThrows(IOException.class, () -> request.receive(in, request.target()));
    assertFalse(Files.exists(dir.resolve("escape")));
  }

  @ParameterizedTest
  @CsvSource({"4097, 0", "1, -2", "1, 5"})
  void rejectsInvalidHeadersBeforeReadingTheName(int length, long size) throws Exception {
    var pull = GuestPull.parse(ID + ":/report", dir, 4);
    var stream = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(stream)) {
      out.writeShort(length);
      out.writeLong(size);
    }
    var in = new DataInputStream(new ByteArrayInputStream(stream.toByteArray()));
    var error = assertThrows(IOException.class, () -> pull.receive(in, pull.target()));
    assertEquals("Invalid entry or pull limit exceeded", error.getMessage());
    assertFalse(Files.exists(pull.target()));
  }

  @Test
  void rejectsMalformedUtf8BeforeCreatingAnEntry() throws Exception {
    var pull = GuestPull.parse(ID + ":/report", dir, 4);
    var stream = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(stream)) {
      out.writeShort(1);
      out.writeLong(-1);
      out.writeByte(0xff);
    }
    var in = new DataInputStream(new ByteArrayInputStream(stream.toByteArray()));
    assertThrows(MalformedInputException.class, () -> pull.receive(in, pull.target()));
    assertFalse(Files.exists(pull.target()));
  }

  @Test
  void rejectsAnEmptyTransferAndBytesAfterTheEndMarker() throws Exception {
    var pull = GuestPull.parse(ID + ":/report", dir, 4);
    var empty = new DataInputStream(new ByteArrayInputStream(new byte[2]));
    var error = assertThrows(IOException.class, () -> pull.receive(empty, pull.target()));
    assertEquals("Invalid guest download", error.getMessage());
    assertFalse(Files.exists(pull.target()));

    var stream = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(stream)) {
      out.writeShort(1);
      out.writeLong(0);
      out.writeByte('.');
      out.writeShort(0);
      out.writeByte(1);
    }
    var extra = new DataInputStream(new ByteArrayInputStream(stream.toByteArray()));
    error = assertThrows(IOException.class, () -> pull.receive(extra, pull.target()));
    assertEquals("Invalid guest download", error.getMessage());
  }

  @Test
  void timeoutAndNonzeroExitNeverPublish() throws Exception {
    var request = GuestPull.parse(ID + ":/report", dir, 16);
    var guest = mock(Guest.class);
    when(guest.pinnedCommand(any())).thenReturn(List.of("sleep", "10"));
    assertThrows(TimeoutException.class, () -> request.download(guest, Duration.ofMillis(100)));
    when(guest.pinnedCommand(any()))
        .thenReturn(
            List.of(
                "sh",
                "-c",
                "printf '\\000\\001\\377\\377\\377\\377\\377\\377\\377\\377.\\000\\000'; exit 3"));
    assertThrows(IOException.class, () -> request.download(guest, Duration.ofSeconds(3)));
    assertEquals(0, dir.toFile().list().length);
  }

  @Test
  void invalidArgumentsFailBeforeConnection() {
    try (var services = mockConstruction(SandboxService.class)) {
      for (String source : List.of("bad:/src", ID + ":relative", ID + ":/", ID + ":/a/../b"))
        assertEquals(2, SandboxCli.execute("pull", source, dir.toString()));
      assertEquals(
          2, SandboxCli.execute("pull", ID + ":/file", dir.toString(), "--max-bytes", "0"));
      assertTrue(services.constructed().isEmpty());
    }
  }
}
