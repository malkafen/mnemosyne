package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WarmPoolFillIT extends WarmPoolITSupport {
  @Test
  void expiredGuestCannotSatisfyTheTargetWhenTheNextGuestFinishesWarming() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var expiry = Instant.ofEpochSecond(idle.expires());
    var now = new AtomicReference<>(expiry.minusSeconds(60));
    pending =
        secondGuest(
            now.get().getEpochSecond(), now.get().plus(pool.specs().ttl()).getEpochSecond());
    try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
      clock.when(Instant::now).thenAnswer(call -> now.get());
      doAnswer(
              call -> {
                Files.writeString(pin(pending), "pin");
                now.set(expiry);
                return null;
              })
          .when(service)
          .ready(pending);
      var failure = assertThrows(IllegalStateException.class, () -> pool.fill(service, 2, false));
      assertTrue(failure.getMessage().contains("Insufficient remaining lifetime"));
      assertEquals("expired", SandboxCli.view(service.find(idle.id())).get("status"));
      assertEquals(pending.id(), pool.acquire(service, Duration.ZERO).id());
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 10})
  void releaseOrderAndMinimumLifetimeProtectEachLease(long minimum) throws Exception {
    var other = secondGuest(pending.created(), pending.created() + 300);
    doAnswer(
            i -> {
              SandboxExtendIT.defineGuest(service.libvirt().connection(), pending);
              SandboxExtendIT.defineGuest(service.libvirt().connection(), other);
              return List.of(pending, other);
            })
        .when(service)
        .warm(any(), eq(false));
    var idle = service.lock(() -> pool.fill(service, 2, false));
    assertEquals(2, idle.size());
    assertNotEquals(idle.get(0).session(), idle.get(1).session());
    var first = service.lock(() -> pool.acquire(service, Duration.ofMinutes(minimum)));
    assertEquals(minimum == 0 ? other.id() : pending.id(), first.id());
    var second = service.lock(() -> pool.acquire(service, Duration.ZERO));
    assertEquals(minimum == 0 ? pending.id() : other.id(), second.id());
    assertNotEquals(first.session(), second.session());
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
  }

  @Test
  void previewAndRefillOnlyRequestTheMissingCountForTheSameOriginalTtl() throws Exception {
    var existing = pool.fill(service, 1, false).get(0);
    doReturn(List.of()).when(service).warm(any(), eq(true));
    pool.fill(service, 2, true);
    var shorter =
        new WarmPool(
            pool.profile(), pool.os(), pool.profile().resolve(pool.os(), null, null, null, "10m"));
    shorter.fill(service, 2, true);
    verify(service).warm(new SandboxService.Request(pool.os(), pool.specs(), 1, null), true);
    verify(service).warm(new SandboxService.Request(pool.os(), shorter.specs(), 2, null), true);
    pending = secondGuest(existing.created(), existing.expires());
    var added = pool.fill(service, 2, false);
    assertEquals(List.of(pending.id()), added.stream().map(Lease::id).toList());
    assertEquals(existing, service.find(existing.id()).lease());
    assertTrue(pool.fill(service, 2, false).isEmpty());
    assertEquals(existing.id(), pool.acquire(service, Duration.ZERO).id());
    assertEquals(pending.id(), pool.acquire(service, Duration.ZERO).id());
  }

  @Test
  void stoppedDuringReadinessNeverGetsAnAssignedSession() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    doAnswer(
            call -> {
              service.libvirt().checked(idle, domain -> domain.destroy());
              return Duration.ofSeconds(10);
            })
        .when(service)
        .remaining(idle);

    var failure =
        assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    assertEquals("Reserved guest stopped", failure.getMessage());
    assertEquals(new SandboxStore.Entry(idle, false), service.find(idle.id()));
  }

  @Test
  void unexpectedLeaseDuringFillPreservesThePublishedGuestAndSkipsFurtherReadiness()
      throws Exception {
    var ordinary = SandboxCliTest.L;
    doAnswer(
            call -> {
              SandboxExtendIT.defineGuest(service.libvirt().connection(), pending);
              return List.of(pending, ordinary);
            })
        .when(service)
        .warm(any(), eq(false));

    var errors = runCli(1, "warm --count 2");
    assertEquals(2, errors.size());
    assertEquals("retained", errors.get(0).path("event").asText());
    assertEquals(ordinary.id(), errors.get(0).path("id").asText());
    assertEquals("Unexpected pool lease", errors.get(1).path("message").asText());
    verify(service).ready(pending);
    verify(service, never()).ready(ordinary);
    assertEquals(pending.id(), pool.acquire(service, Duration.ZERO).id());
  }

  @Test
  void cliPreviewsFillsAndClaimsAnIdleGuestWithOnePersistentIdentity() throws Exception {
    doReturn(List.of(pending)).when(service).warm(any(), eq(true));
    var plan = runCli(0, "warm --dry-run").get(0);
    assertEquals(1, plan.size());
    assertEquals("planned", plan.at("/0/status").asText());
    verify(service).warm(new SandboxService.Request(pool.os(), pool.specs(), 1, null), true);
    verify(service, never()).ready(any());
    assertTrue(service.list().isEmpty());

    var added = runCli(0, "warm").get(0);
    assertEquals(1, added.size());
    assertEquals("warm", added.at("/0/status").asText());
    assertEquals(pending.id(), added.at("/0/id").asText());
    assertNotEquals(pending.session(), added.at("/0/session").asText());
    var fullPool = runCli(0, "warm --dry-run").get(0);
    assertTrue(fullPool.isArray());
    assertTrue(fullPool.isEmpty());
    var tooShort = runCli(1, "acquire --ttl 2h");
    assertEquals("failed", tooShort.get(0).path("error").asText());
    assertEquals(added.at("/0/session").asText(), service.find(pending.id()).lease().session());

    var guest = runCli(0, "acquire --ttl 15m").get(0);
    assertTrue(guest.isObject());
    assertEquals("ready", guest.path("status").asText());
    assertEquals(pending.id(), guest.path("id").asText());
    assertEquals(added.at("/0/expiresAt"), guest.path("expiresAt"));
    assertNotEquals(added.at("/0/session"), guest.path("session"));
    assertEquals(
        service.store.runningGuest(pending.id()).session(), guest.path("session").asText());
    var rejected = runCli(1, "acquire");
    assertEquals(1, rejected.size());
    assertEquals("failed", rejected.get(0).path("error").asText());
    assertTrue(rejected.get(0).path("message").asText().contains("No matching warm guests"));
    verify(service, times(6)).lock(any());
    verify(service).warm(any(), eq(false));
    verify(service, never()).provision(any(), anyBoolean());
  }
}
