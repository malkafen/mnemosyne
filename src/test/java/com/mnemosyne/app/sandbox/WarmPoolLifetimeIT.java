package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WarmPoolLifetimeIT extends WarmPoolITSupport {
  @ParameterizedTest
  @ValueSource(
      strings = {"image", "dns", "ipRange", "gateway", "guestKey", "host", "port", "cpuMode"})
  void changedProfileNeverClaimsAnEarlierReservation(String field) throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var yaml = Files.readString(dir.resolve("pool.yml"));
    var replacement =
        switch (field) {
          case "image" -> yaml.replace("debian-13-genericcloud-amd64.qcow2", "replacement.qcow2");
          case "dns" -> yaml.replace("dns: [192.0.2.1]", "dns: [192.0.2.2]");
          case "ipRange" -> yaml.replace("192.0.2.19/24", "192.0.2.20/24");
          case "gateway" -> yaml.replace("gateway: 192.0.2.1", "gateway: 192.0.2.2");
          case "guestKey" -> yaml.replace("/keys/guest", "/keys/other");
          case "cpuMode" -> yaml + "\ncpuMode: host-passthrough\n";
          case "host" -> yaml.replace("hv.example.com", "other.example.com");
          default -> yaml.replace("port: 22", "port: 2222");
        };
    var profile = SandboxProfile.load(Files.writeString(dir.resolve("updated.yml"), replacement));
    var changed = new WarmPool(profile, pool.os(), profile.defaults());
    assertThrows(IllegalStateException.class, () -> changed.acquire(service, Duration.ZERO));
    assertEquals(idle, service.find(idle.id()).lease());
  }

  @Test
  void lifetimeFallsBelowMinimumBeforeMetadataWriteAndLeaseStaysAvailable() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var minimum = Duration.ofMinutes(5);
    var cutoff = Instant.ofEpochSecond(idle.expires()).minus(minimum);
    var now = new AtomicReference<>(cutoff.minusSeconds(1));
    try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
      clock.when(Instant::now).thenAnswer(call -> now.get());
      doAnswer(
              call -> {
                now.set(cutoff);
                return Duration.ofSeconds(10);
              })
          .when(service)
          .remaining(idle);

      var failure = assertThrows(IllegalStateException.class, () -> pool.acquire(service, minimum));
      assertTrue(failure.getMessage().contains("Insufficient remaining lifetime"));
      assertEquals(idle, service.find(idle.id()).lease());
      assertEquals(idle.id(), pool.acquire(service, minimum.minusSeconds(1)).id());
    }
  }

  @Test
  void lifetimeFallsBelowMinimumAfterCommitAndGuestIsRetainedOnlyOnce() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var minimum = Duration.ofMinutes(5);
    var cutoff = Instant.ofEpochSecond(idle.expires()).minus(minimum);
    var now = new AtomicReference<>(cutoff.minusSeconds(1));
    var stderr = System.err;
    var bytes = new ByteArrayOutputStream();
    try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS);
        var store = mockStatic(SandboxStore.class, CALLS_REAL_METHODS);
        var events = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      clock.when(Instant::now).thenAnswer(call -> now.get());
      store
          .when(() -> SandboxStore.writeLease(any(), eq(idle), any()))
          .thenAnswer(
              call -> {
                call.callRealMethod();
                now.set(cutoff);
                return null;
              });
      System.setErr(events);
      var failure = assertThrows(IllegalStateException.class, () -> pool.acquire(service, minimum));
      assertTrue(failure.getMessage().contains("Insufficient remaining lifetime"));
      assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    } finally {
      System.setErr(stderr);
    }

    var assigned = service.store.runningGuest(idle.id());
    assertFalse(assigned.reserved());
    assertEquals(idle.withSession(assigned.session()), assigned);
    var lines = bytes.toString(StandardCharsets.UTF_8).lines().toList();
    assertEquals(1, lines.size());
    var event = new ObjectMapper().readTree(lines.get(0));
    assertEquals("retained", event.path("event").asText());
    assertEquals(assigned.id(), event.path("id").asText());
    assertEquals(assigned.session(), event.path("session").asText());
  }
}
