package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.utils.XmlUtil;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.*;

class SandboxStoreTest {
  final Lease lease =
      new Lease(
          "sb-" + "a".repeat(32),
          "ci",
          "run",
          "lab",
          "lab-net",
          "debian",
          "192.0.2.10/24",
          1,
          1024,
          10,
          10,
          100,
          null);
  final Connect connection = mock(Connect.class);
  final SandboxStore store = new SandboxStore(connection, "ci", "lab", "lab-net");
  final Domain d = mock(Domain.class);
  final StoragePool pool = mock(StoragePool.class);
  final StorageVol root = mock(StorageVol.class), seed = mock(StorageVol.class);
  final String xml =
      "<domain><name>"
          + lease.id()
          + "</name><uuid>"
          + lease.uuid()
          + "</uuid>"
          + lease.metadata()
          + "<devices><disk type='file'><source file='/pool/"
          + lease.root()
          + "'/></disk><disk type='file'><source file='/pool/"
          + lease.seed()
          + "'/></disk><interface><source network='lab-net'/></interface></devices></domain>";

  @BeforeEach
  void setup() throws Exception {
    when(connection.domainLookupByUUIDString(lease.uuid())).thenReturn(d);
    when(connection.storagePoolLookupByName("lab")).thenReturn(pool);
    when(pool.storageVolLookupByName(lease.root())).thenReturn(root);
    when(pool.storageVolLookupByName(lease.seed())).thenReturn(seed);
    when(root.getName()).thenReturn(lease.root());
    when(seed.getName()).thenReturn(lease.seed());
    when(root.getPath()).thenReturn("/pool/" + lease.root());
    when(seed.getPath()).thenReturn("/pool/" + lease.seed());
    when(d.getName()).thenReturn(lease.id());
    when(d.getUUIDString()).thenReturn(lease.uuid());
    when(d.isPersistent()).thenReturn(1);
    when(d.isActive()).thenReturn(1);
    when(d.getXMLDesc(anyInt())).thenReturn(xml);
    when(connection.listAllDomains(0)).thenReturn(new Domain[] {d});
  }

  @Test
  void identityAndExpiry() throws Exception {
    assertEquals(lease, Lease.parse(XmlUtil.parse(xml).getDocumentElement()).orElseThrow());
    assertFalse(lease.expired(Instant.ofEpochSecond(99)));
    assertTrue(lease.expired(Instant.ofEpochSecond(100)));
    assertFalse(lease.metadata().contains("name="));
    var entries = store.all();
    assertEquals(1, entries.size());
    assertFalse(SandboxCli.view(entries.get(0)).containsKey("name"));
    assertThrows(IllegalArgumentException.class, () -> Lease.uuid("production"));
  }

  @Test
  void guestAccessOnlyReadsTheRequestedDomain() throws Exception {
    var live = xml.replace("expires=\"100\"", "expires=\"4102444800\"");
    when(d.getXMLDesc(anyInt())).thenReturn(live);
    assertEquals(lease.id(), store.runningGuest(lease.id()).id());
    verify(connection).domainLookupByUUIDString(lease.uuid());
    verifyNoMoreInteractions(connection);
    verify(d).getXMLDesc(0);
    verify(d).getXMLDesc(Domain.XMLFlags.INACTIVE);
    verify(d).free();
  }

  @Test
  void guestAccessRejectsExpiredStoppedAndTransientDomains() throws Exception {
    assertThrows(IllegalStateException.class, () -> store.runningGuest(lease.id()));
    when(d.getXMLDesc(anyInt()))
        .thenReturn(xml.replace("expires=\"100\"", "expires=\"4102444800\""));
    when(d.isActive()).thenReturn(0);
    assertThrows(IllegalStateException.class, () -> store.runningGuest(lease.id()));
    when(d.isActive()).thenReturn(1);
    when(d.isPersistent()).thenReturn(0);
    assertThrows(IllegalStateException.class, () -> store.runningGuest(lease.id()));
    verify(d, times(3)).free();
  }

  @Test
  void guestAccessRequiresMatchingIdentityNetworkAndProfile() throws Exception {
    var live = xml.replace("expires=\"100\"", "expires=\"4102444800\"");
    when(d.getXMLDesc(anyInt())).thenReturn(live);
    var foreign = new SandboxStore(connection, "other", "lab", "lab-net");
    assertThrows(IllegalArgumentException.class, () -> foreign.runningGuest(lease.id()));
    var other = "sb-" + "b".repeat(32);
    when(connection.domainLookupByUUIDString(Lease.uuid(other))).thenReturn(d);
    assertThrows(IllegalArgumentException.class, () -> store.runningGuest(other));
    when(d.getXMLDesc(Domain.XMLFlags.INACTIVE))
        .thenReturn(live.replace("owner=\"ci\"", "owner=\"other\""));
    assertThrows(IllegalStateException.class, () -> store.runningGuest(lease.id()));
    when(d.getXMLDesc(0)).thenReturn(live.replace("network='lab-net'", "network='other'"));
    assertThrows(IllegalStateException.class, () -> store.runningGuest(lease.id()));
  }

  @Test
  void extensionRequiresUnexpiredOwnedGuestAndVerifiedStorage() throws Exception {
    var extra = Duration.ofMinutes(1);
    var limit = Duration.ofHours(2);
    assertThrows(IllegalStateException.class, () -> store.extend(lease.id(), extra, limit));
    String active = activeXml();
    when(d.getXMLDesc(anyInt())).thenReturn(active);
    var foreign = new SandboxStore(connection, "other", store.pool(), store.network());
    assertThrows(IllegalArgumentException.class, () -> foreign.extend(lease.id(), extra, limit));
    assertThrows(IllegalArgumentException.class, () -> store.extend(lease.id(), limit, limit));
    when(d.getXMLDesc(Domain.XMLFlags.INACTIVE)).thenReturn(active.replace("/pool/", "/other/"));
    assertThrows(IllegalStateException.class, () -> store.extend(lease.id(), extra, limit));
    verify(d, never()).setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
  }

  @Test
  void extensionVerifiesBothDefinitionsAfterTheWrite() throws Exception {
    String active = activeXml();
    var old = Lease.parse(XmlUtil.parse(active).getDocumentElement()).orElseThrow();
    var extra = Duration.ofMinutes(1);
    var limit = Duration.ofHours(2);
    var next = old.extend(extra, limit);
    when(d.getXMLDesc(anyInt())).thenReturn(active);
    doAnswer(
            i -> {
              when(d.getXMLDesc(0)).thenReturn(active.replace(old.metadata(), next.metadata()));
              return null;
            })
        .when(d)
        .setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    assertThrows(IllegalStateException.class, () -> store.extend(lease.id(), extra, limit));
    verify(d)
        .setMetadata(
            Domain.MetadataType.ELEMENT,
            next.metadataElement(),
            "m",
            Lease.NS,
            Domain.ModificationImpact.CONFIG | Domain.ModificationImpact.LIVE);
  }

  private String activeXml() {
    long now = Instant.now().getEpochSecond();
    return xml.replace("created=\"10\"", "created=\"" + now + "\"")
        .replace("expires=\"100\"", "expires=\"" + (now + 3600) + "\"");
  }

  @Test
  void cannotTargetOtherOwners() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> new SandboxStore(connection, "other", "lab", "lab-net").destroy(lease));
    verify(connection, never()).domainLookupByUUIDString(anyString());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "mnemosyne-sandbox",
        "/pool/",
        "lab-net",
        "owner=",
        "<uuid>",
        "<name>",
        "<lease",
        "<disk",
        "<metadata"
      })
  void alteredActiveDefinitionBlocksDestroy(String part) throws Exception {
    when(d.getXMLDesc(0)).thenReturn(xml.replace(part, part + "Z"));
    assertThrows(Exception.class, () -> store.destroy(lease));
    verify(d, never()).destroy();
    verify(d, never()).undefine();
    verify(root, never()).delete(0);
  }

  @Test
  void ignoresProductionAndRejectsSplitOwnership() throws Exception {
    when(d.getXMLDesc(anyInt())).thenReturn(xml.replace("mnemosyne-sandbox", "mnemosyne"));
    assertTrue(store.all().isEmpty());
    when(d.getXMLDesc(0)).thenReturn(xml);
    assertThrows(IllegalStateException.class, store::all);
  }

  @Test
  void backingFileOnAnotherActiveGuestStopsDeletion() throws Exception {
    var other = mock(Domain.class);
    when(other.isActive()).thenReturn(1);
    when(other.getXMLDesc(0))
        .thenReturn(
            "<domain><devices><disk><backingStore><source file='/pool/"
                + lease.root()
                + "'/></backingStore></disk></devices></domain>");
    when(connection.listAllDomains(0)).thenReturn(new Domain[] {d, other});
    assertThrows(IllegalStateException.class, () -> store.destroy(lease));
    verify(d, never()).destroy();
  }

  @Test
  void neverDeletesAfterFailedUndefineOrReplacement() throws Exception {
    when(d.isActive()).thenReturn(0);
    assertThrows(IllegalStateException.class, () -> store.destroy(lease));
    verify(d).undefine();
    verify(root, never()).delete(0);
    verify(seed, never()).delete(0);
  }

  @Test
  void missingSeedReleasesOnlyAcquiredHandles() throws Exception {
    var failure = new IllegalStateException("Missing seed");
    when(pool.storageVolLookupByName(lease.seed())).thenThrow(failure);
    assertSame(failure, assertThrows(IllegalStateException.class, () -> store.destroy(lease)));
    var order = inOrder(root, pool, d);
    order.verify(root).free();
    order.verify(pool).free();
    order.verify(d).free();
    verifyNoInteractions(seed);
    verify(root, never()).delete(anyInt());
    verify(d, never()).destroy();
    verify(d, never()).undefine();
  }

  @Test
  void failedActionReleasesVolumesWithoutDeletingThem() throws Exception {
    when(connection.listAllDomains(0)).thenReturn(new Domain[0]);
    var failure = new IllegalStateException("Failed action");
    assertSame(
        failure,
        assertThrows(
            IllegalStateException.class,
            () ->
                store.checked(
                    lease,
                    domain -> {
                      throw failure;
                    })));
    verify(d, never()).destroy();
    verify(d, never()).undefine();
    verify(root, never()).delete(anyInt());
    verify(seed, never()).delete(anyInt());
    verifyHandlesReleased();
  }

  @Test
  void failedRootDeletionReleasesVolumesAndLeavesSeedIntact() throws Exception {
    when(connection.listAllDomains(0)).thenReturn(new Domain[0]);
    when(d.isActive()).thenReturn(0);
    var failure = new IllegalStateException("Failed deletion");
    doThrow(failure).when(root).delete(0);
    assertSame(failure, assertThrows(IllegalStateException.class, () -> store.destroy(lease)));
    verify(d).undefine();
    verify(seed, never()).delete(anyInt());
    verifyHandlesReleased();
  }

  private void verifyHandlesReleased() throws Exception {
    var order = inOrder(seed, root, pool, d);
    order.verify(seed).free();
    order.verify(root).free();
    order.verify(pool).free();
    order.verify(d).free();
  }

  @Test
  void destroysInOrderOnlyAfterRechecking() throws Exception {
    when(connection.listAllDomains(0)).thenReturn(new Domain[] {d}).thenReturn(new Domain[0]);
    doAnswer(
            i -> {
              when(d.isActive()).thenReturn(0);
              return null;
            })
        .when(d)
        .destroy();
    store.destroy(lease);
    var order = inOrder(d, root, seed);
    order.verify(d).destroy();
    order.verify(d).undefine();
    order.verify(root).delete(0);
    order.verify(seed).delete(0);
  }
}
