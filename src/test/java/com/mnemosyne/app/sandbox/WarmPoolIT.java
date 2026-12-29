package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WarmPoolIT extends WarmPoolITSupport {
  @Test
  void acquiredGuestKeepsExpiryAndCannotBeClaimedAgain() throws Exception {
    var idle = service.lock(() -> pool.fill(service, 1, false)).get(0);
    assertEquals("warm", SandboxCli.view(service.find(idle.id())).get("status"));
    assertThrows(IllegalStateException.class, () -> service.store.runningGuest(idle.id()));
    assertThrows(IllegalStateException.class, () -> service.usable(idle.id()));
    assertThrows(IllegalStateException.class, () -> service.reset(idle.id()));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ofHours(1)));
    Files.delete(pin(idle));
    assertThrows(IOException.class, () -> pool.acquire(service, Duration.ZERO));
    Files.writeString(pin(idle), "pin");
    assertTrue(pool.fill(service, 1, false).isEmpty());
    var acquired = service.lock(() -> pool.acquire(service, Duration.ofMinutes(5)));
    assertFalse(acquired.reserved());
    assertEquals(idle.withSession(acquired.session()), acquired);
    assertEquals(acquired, service.store.runningGuest(acquired.id()));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    verify(service, times(1)).warm(any(), eq(false));
  }

  @Test
  void unreadyGuestCannotBeClaimedOrUsed() throws Exception {
    doThrow(new IOException("not ready")).when(service).ready(any());
    assertThrows(IOException.class, () -> pool.fill(service, 1, false));
    assertEquals(pending, service.find(pending.id()).lease());
    assertThrows(IllegalStateException.class, () -> service.store.runningGuest(pending.id()));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void fillDoesNotCountGuestsWhosePinIsMissing(boolean dry) throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    Files.delete(pin(idle));
    assertThrows(IOException.class, () -> pool.fill(service, 1, dry));
    assertEquals(idle, service.find(idle.id()).lease());
    verify(service, times(1)).warm(any(), anyBoolean());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "suffix", "address", "future", "cpu", "ram", "disk", "os", "name", "expired", "ttl"
      })
  void malformedAndIncompatibleReservationsAreIgnored(String field) throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var changed = changedLease(idle, field);
    service.libvirt().checked(idle, d -> SandboxStore.writeLease(d, idle, changed));
    var failure =
        assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    assertTrue(failure.getMessage().contains("No matching"));
    assertEquals(changed, service.find(idle.id()).lease());
    verify(service, never()).guest(changed);
  }

  private Lease changedLease(Lease idle, String field) {
    return new Lease(
        idle.id(),
        idle.owner(),
        field.equals("suffix") ? idle.session() + "-extra" : idle.session(),
        idle.pool(),
        idle.network(),
        field.equals("os") ? "other" : idle.os(),
        field.equals("address") ? "192.0.2.200/24" : idle.cidr(),
        field.equals("cpu") ? 2 : idle.cpu(),
        field.equals("ram") ? 2048 : idle.ram(),
        field.equals("disk") ? 11 : idle.disk(),
        field.equals("future") ? idle.created() + 900 : idle.created() - 30,
        changedExpiry(idle, field),
        field.equals("name") ? "worker" : null);
  }

  private long changedExpiry(Lease idle, String field) {
    return switch (field) {
      case "expired" -> idle.created();
      case "ttl" -> idle.expires() + 7200;
      default -> idle.expires();
    };
  }

  @Test
  void failedProbeLeavesAnIdleLeaseReservedAndPreviewDoesNotOpenSsh() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    probe = List.of("false");
    assertTrue(pool.fill(service, 1, true).isEmpty());
    assertThrows(IOException.class, () -> pool.fill(service, 1, false));
    assertThrows(IOException.class, () -> pool.acquire(service, Duration.ZERO));
    assertEquals(idle, service.find(idle.id()).lease());
    assertThrows(IllegalStateException.class, () -> service.store.runningGuest(idle.id()));
  }

  @Test
  void aLostPinDuringInitialReadinessCannotPublishAnIdleGuest() throws Exception {
    doNothing().when(service).ready(any());
    assertThrows(IOException.class, () -> pool.fill(service, 1, false));
    assertEquals(pending, service.find(pending.id()).lease());
  }

  @Test
  void stoppedReservationRemainsUnavailable() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    service.libvirt().checked(idle, d -> d.destroy());
    assertEquals("stopped", SandboxCli.view(service.find(idle.id())).get("status"));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
  }

  @Test
  void snapshotBlocksAClaimBeforeTheSshProbe() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    service
        .libvirt()
        .checked(
            idle,
            d ->
                d.snapshotCreateXML("<domainsnapshot><name>unexpected</name></domainsnapshot>")
                    .free());
    probe = List.of("false");
    var failure =
        assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    assertTrue(failure.getMessage().contains("snapshot"));
    assertEquals(idle, service.find(idle.id()).lease());
  }
}
