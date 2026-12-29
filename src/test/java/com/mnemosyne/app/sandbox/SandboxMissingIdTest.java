package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Domain;
import org.libvirt.Error;
import org.libvirt.LibvirtException;

class SandboxMissingIdTest {
  private static final Lease LEASE = SandboxCliTest.L;

  @TempDir Path dir;

  private JsonNode error(int expected, String command) throws Exception {
    return error(expected, command, SandboxCliTest.FILE);
  }

  private JsonNode error(int expected, String command, String profile) throws Exception {
    var stdout = System.out;
    var stderr = System.err;
    var output = new ByteArrayOutputStream();
    var errors = new ByteArrayOutputStream();
    var home = System.getProperty("user.home");
    try (var out = new PrintStream(output, true, StandardCharsets.UTF_8);
        var err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      System.setErr(err);
      System.setProperty("user.home", dir.toString());
      String args = "-f " + profile + " " + command.formatted(LEASE.id());
      assertEquals(expected, SandboxCli.execute(args.split(" ")));
      assertEquals(0, output.size());
      assertEquals(1, errors.toString(StandardCharsets.UTF_8).lines().count());
      return new ObjectMapper().readTree(errors.toByteArray());
    } finally {
      System.setProperty("user.home", home);
      System.setOut(stdout);
      System.setErr(stderr);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "inspect %s",
        "wait %s",
        "snapshot %s baseline",
        "snapshots %s",
        "restore %s baseline",
        "reset %s",
        "exec %s -- true",
        "copy README.md %s:/tmp/demo",
        "sync configs %s:/tmp/demo",
        "pull %s:/tmp/demo target",
        "extend %s --ttl 1m"
      })
  void absentIdHasTheSameErrorAcrossCommands(String command) throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = SandboxCliTest.connect(hypervisor);
      var missing = mock(LibvirtException.class);
      var details = mock(Error.class);
      when(details.getCode()).thenReturn(Error.ErrorNumber.VIR_ERR_NO_DOMAIN);
      when(missing.getError()).thenReturn(details);
      when(conn.domainLookupByUUIDString(LEASE.uuid())).thenThrow(missing);

      var response = error(2, command);
      assertEquals("invalid_request", response.path("error").asText());
      assertEquals("Sandbox not found in this profile", response.path("message").asText());
    }
  }

  private JsonNode macError(int expected, String command, String reply) throws Exception {
    var process = mock(Process.class);
    when(process.getOutputStream()).thenReturn(new ByteArrayOutputStream());
    when(process.getInputStream())
        .thenReturn(new ByteArrayInputStream(reply.getBytes(StandardCharsets.UTF_8)));
    try (var transport =
        mockConstruction(
            GuestTransport.class,
            (client, context) -> when(client.start(any())).thenReturn(process))) {
      return error(expected, command, "configs/sandbox.macos.example.yml");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"inspect %s", "exec %s -- true", "wait %s", "extend %s --ttl 1m"})
  void missingMacLeaseIsAnInvalidRequest(String command) throws Exception {
    var response = macError(2, command, "{\"result\":null}");
    assertEquals("invalid_request", response.path("error").asText());
    assertEquals("Sandbox not found in this profile", response.path("message").asText());
  }

  @Test
  void macHelperFailureIsOperational() throws Exception {
    var response = macError(1, "inspect %s", "{\"error\":\"Cannot verify QEMU process\"}");
    assertEquals("failed", response.path("error").asText());
    assertEquals("Cannot verify QEMU process", response.path("message").asText());
  }

  @Test
  void transportFailureIsOperational() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = SandboxCliTest.connect(hypervisor);
      var failure = mock(LibvirtException.class);
      var details = mock(Error.class);
      when(details.getCode()).thenReturn(Error.ErrorNumber.VIR_ERR_RPC);
      when(failure.getError()).thenReturn(details);
      when(failure.getMessage()).thenReturn("connection lost");
      when(conn.domainLookupByUUIDString(LEASE.uuid())).thenThrow(failure);
      var response = error(1, "exec %s -- true");
      assertEquals("failed", response.path("error").asText());
      assertEquals("connection lost", response.path("message").asText());
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  void aForeignIdDoesNotRevealGuestState(int active) throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = SandboxCliTest.connect(hypervisor);
      var guest = mock(Domain.class);
      when(conn.domainLookupByUUIDString(LEASE.uuid())).thenReturn(guest);
      when(guest.isPersistent()).thenReturn(1);
      when(guest.isActive()).thenReturn(active);
      when(guest.getXMLDesc(anyInt()))
          .thenReturn(
              "<domain><name>%s</name><uuid>%s</uuid>%s</domain>"
                  .formatted(LEASE.id(), LEASE.uuid(), LEASE.metadata()));
      var response = error(2, "exec %s -- true");
      assertEquals("invalid_request", response.path("error").asText());
      assertEquals("Sandbox not found in this profile", response.path("message").asText());
      verify(guest).free();
    }
  }
}
