package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.Hypervisor;
import com.mnemosyne.app.model.CpuMode;
import com.mnemosyne.app.utils.XmlUtil;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.libvirt.*;
import org.mockito.ArgumentCaptor;

class ProvisionerTest {
  private static final String ID = "sb-0123456789abcdef0123456789abcdef";
  private static final String UUID = "01234567-89ab-cdef-0123-456789abcdef";
  private static final String META =
      "<metadata><m:mnemosyne xmlns:m='"
          + XmlUtil.MNEM_NS
          + "'><m:managedBy>mnemosyne-sandbox</m:managedBy><m:serverId>"
          + ID
          + "</m:serverId></m:mnemosyne></metadata>";

  private final Connect conn = mock(Connect.class);
  private final StoragePool pool = mock(StoragePool.class);
  private final StorageVol base = mock(StorageVol.class);
  private final StorageVol root = mock(StorageVol.class);
  private final StorageVol media = mock(StorageVol.class);
  private final Domain live = mock(Domain.class);
  private final Stream stream = mock(Stream.class);

  private void create() throws Exception {
    create(CpuMode.HOST_MODEL);
  }

  private void create(CpuMode mode) throws Exception {
    Seed seed = mock(Seed.class);
    when(seed.id()).thenReturn(ID);
    when(seed.iso()).thenReturn(new byte[] {1, 2, 3});
    when(seed.mac()).thenReturn("02:01:23:45:67:89");
    var specs = new SandboxProfile.Specs(1, 768, 10, Duration.ofMinutes(30));
    new Provisioner(conn, "pool", "lab", mode).create(seed, META, "base.qcow2", specs);
  }

  private void prepare() throws Exception {
    when(conn.listAllDomains(0)).thenReturn(new Domain[0]);
    Network net = mock(Network.class);
    when(conn.networkLookupByName("lab")).thenReturn(net);
    when(net.isActive()).thenReturn(1);
    when(conn.storagePoolLookupByName("pool")).thenReturn(pool);
    when(pool.isActive()).thenReturn(1);
    when(pool.getXMLDesc(0)).thenReturn("<pool type='dir'/>");
    when(pool.listVolumes()).thenReturn(new String[] {"base.qcow2"});
    when(pool.storageVolLookupByName("base.qcow2")).thenReturn(base);
    when(base.getXMLDesc(0)).thenReturn("<volume><target><format type='qcow2'/></target></volume>");
    when(base.getPath()).thenReturn("/pool/a&b/base.qcow2");
    StorageVolInfo info = mock(StorageVolInfo.class);
    info.capacity = 3L << 30;
    when(base.getInfo()).thenReturn(info);
    when(pool.storageVolCreateXML(anyString(), eq(0))).thenReturn(root, media);
    when(root.getPath()).thenReturn("/pool/a&b/" + ID + ".qcow2");
    when(media.getPath()).thenReturn("/pool/a&b/" + ID + "-seed.iso");
    when(conn.streamNew(0)).thenReturn(stream);
    when(stream.write(any()))
        .thenAnswer(
            call -> {
              ByteBuffer bytes = call.getArgument(0);
              bytes.get();
              return 1;
            });
    when(conn.domainCreateXML(anyString(), eq(0))).thenReturn(live);
    when(live.isActive()).thenReturn(1);
    when(live.getName()).thenReturn(ID);
    when(live.getUUIDString()).thenReturn(UUID);
    when(conn.domainDefineXML(anyString())).thenReturn(mock(Domain.class));
  }

  private SandboxProfile prepareProfile(Path dir, String mode) throws Exception {
    prepare();
    when(pool.storageVolCreateXML(anyString(), eq(0))).thenReturn(root, media, root, media);
    SandboxCliTest.profile(dir);
    Path file = dir.resolve("lab.yml");
    Files.writeString(
        file,
        Files.readString(file)
                .replace("lab-images", "pool")
                .replace("lab-net", "lab")
                .replace("debian-13-genericcloud-amd64.qcow2", "base.qcow2")
            + (mode == null ? "" : "\ncpuMode: " + mode + "\n"));
    var info = mock(StoragePoolInfo.class);
    info.available = 100L << 30;
    when(pool.getInfo()).thenReturn(info);
    when(conn.getFreeMemory()).thenReturn(8L << 30);
    when(conn.domainCreateXML(anyString(), eq(0)))
        .thenAnswer(
            call -> {
              var doc = XmlUtil.parse(call.getArgument(0));
              var xpath = XPathFactory.newInstance().newXPath();
              when(live.getName()).thenReturn(xpath.evaluate("/domain/name", doc));
              when(live.getUUIDString()).thenReturn(xpath.evaluate("/domain/uuid", doc));
              return live;
            });
    return SandboxProfile.load(file);
  }

  @ParameterizedTest
  @CsvSource({
    ",,host-model",
    "host-passthrough,,host-passthrough",
    "host-model,host-passthrough,host-passthrough",
    "host-passthrough,host-model,host-model"
  })
  void taskCpuModeReachesBothLiveAndPersistentXml(
      String mode, String override, String expected, @TempDir Path dir) throws Exception {
    var profile = prepareProfile(dir, mode);
    var file =
        Files.writeString(
            dir.resolve("task.yml"),
            "os: debian-13\ncpu: 4\nrun: [pwd]\n"
                + (override == null ? "" : "cpuMode: " + override));
    var request = TaskDefinition.load(file).request(profile);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var seeds =
            mockConstruction(
                Seed.class,
                (seed, context) -> {
                  when(seed.id()).thenReturn((String) context.arguments().get(0));
                  when(seed.mac()).thenReturn("02:01:23:45:67:89");
                  when(seed.iso()).thenReturn(new byte[] {1, 2, 3});
                })) {
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenReturn(conn);
      try (var service = spy(new SandboxService(profile, dir, Duration.ofMinutes(1)))) {
        var lease = service.provision(request, false).get(0);
        assertBootCpu(lease, expected);
        clearInvocations(conn);
        doReturn(new SandboxStore.Entry(lease, true)).when(service).find(lease.id());
        doNothing().when(service).remove(lease);
        var replacement = service.reset(lease.id());
        assertThat(replacement.id()).isNotEqualTo(lease.id());
        assertBootCpu(replacement, profile.cpuMode().value());
      }
      verify(conn).close();
    }
  }

  private void assertBootCpu(Lease lease, String mode) throws Exception {
    var boot = ArgumentCaptor.forClass(String.class);
    verify(conn).domainCreateXML(boot.capture(), eq(0));
    verify(conn).domainDefineXML(boot.getValue());
    var doc = XmlUtil.parse(boot.getValue());
    var xpath = XPathFactory.newInstance().newXPath();
    assertThat(xpath.evaluate("/domain/name", doc)).isEqualTo(lease.id());
    assertThat(xpath.evaluate("count(/domain/cpu)", doc)).isEqualTo("1");
    assertThat(xpath.evaluate("/domain/cpu/@mode", doc)).isEqualTo(mode);
    assertThat(xpath.evaluate("/domain/vcpu", doc)).isEqualTo("4");
  }

  @ParameterizedTest
  @EnumSource(CpuMode.class)
  void createsSparseOverlayAndBootsAgainstTheUploadedSeed(CpuMode mode) throws Exception {
    prepare();
    create(mode);
    var xml = ArgumentCaptor.forClass(String.class);
    verify(pool, times(2)).storageVolCreateXML(xml.capture(), eq(0));
    var xpath = XPathFactory.newInstance().newXPath();
    var volume = XmlUtil.parse(xml.getAllValues().get(0));
    assertThat(xpath.evaluate("/volume/backingStore/path", volume)).isEqualTo(base.getPath());
    assertThat(xpath.evaluate("/volume/allocation", volume)).isEqualTo("0");
    assertThat(xpath.evaluate("/volume/capacity", volume)).isEqualTo("10");
    assertThat(xpath.evaluate("/volume/capacity/@unit", volume)).isEqualTo("GiB");
    assertThat(xml.getValue()).contains(ID + "-seed.iso", "<capacity>3</capacity>");
    var boot = ArgumentCaptor.forClass(String.class);
    var order = inOrder(media, stream, conn);
    order.verify(media).upload(stream, 0, 3, 0);
    order.verify(stream, times(3)).write(any());
    order.verify(stream).finish();
    order.verify(conn).domainCreateXML(boot.capture(), eq(0));
    order.verify(conn).domainDefineXML(boot.getValue());
    var domain = XmlUtil.parse(boot.getValue());
    assertThat(xpath.evaluate("/domain/cpu/@mode", domain)).isEqualTo(mode.value());
    assertThat(xpath.evaluate("/domain/vcpu", domain)).isEqualTo("1");
    assertThat(xpath.evaluate("/domain/memory", domain)).isEqualTo("768");
    assertThat(xpath.evaluate("/domain/memory/@unit", domain)).isEqualTo("MiB");
    assertThat(xpath.evaluate("/domain/uuid", domain)).isEqualTo(UUID);
    assertThat(xpath.evaluate("/domain/devices/disk[1]/source/@file", domain))
        .isEqualTo(root.getPath());
    assertThat(xpath.evaluate("/domain/devices/disk[readonly]/source/@file", domain))
        .isEqualTo(media.getPath());
    assertThat(boot.getValue()).contains(META, "02:01:23:45:67:89");
    verify(root, never()).delete(anyInt());
    verify(media, never()).delete(anyInt());
    verify(base, never()).delete(anyInt());
  }

  @Test
  void domainWithMatchingUuidOrNameIsUntouched() throws Exception {
    prepare();
    Domain existing = mock(Domain.class);
    when(existing.getUUIDString()).thenReturn(UUID);
    when(existing.getName()).thenReturn("prod", ID);
    when(conn.listAllDomains(0)).thenReturn(new Domain[] {existing});
    assertThatIllegalStateException()
        .isThrownBy(this::create)
        .withMessageContaining("already in use");
    assertThatIllegalStateException()
        .isThrownBy(this::create)
        .withMessageContaining("already in use");
    verify(existing, never()).destroy();
    verify(conn, never()).domainDefineXML(anyString());
    verify(pool, never()).storageVolCreateXML(anyString(), anyInt());
  }

  @Test
  void rejectsExistingVolumesBeforeWriting() throws Exception {
    prepare();
    when(pool.listVolumes())
        .thenReturn(new String[] {ID + "-seed.iso"}, new String[] {ID + ".qcow2"});
    assertThatIllegalStateException().isThrownBy(this::create);
    assertThatIllegalStateException().isThrownBy(this::create);
    verify(pool, never()).storageVolCreateXML(anyString(), anyInt());
    verify(conn, never()).domainCreateXML(anyString(), anyInt());
  }

  @Test
  void refusesUndersizedOrNonQcow2Bases() throws Exception {
    prepare();
    base.getInfo().capacity = 11L << 30;
    assertThatIllegalArgumentException()
        .isThrownBy(this::create)
        .withMessageContaining("disk size");
    when(base.getXMLDesc(0)).thenReturn("<volume><target><format type='raw'/></target></volume>");
    assertThatIllegalArgumentException().isThrownBy(this::create).withMessageContaining("qcow2");
    verify(pool, never()).storageVolCreateXML(anyString(), anyInt());
    verify(base, never()).delete(anyInt());
  }

  @Test
  void preservesFirstVolumeFailureWhenRecheckingOwnershipFails() throws Exception {
    prepare();
    var failure = new IllegalStateException("volume creation failed");
    var cleanup = new IllegalStateException("domain lookup failed");
    when(pool.storageVolCreateXML(anyString(), eq(0))).thenThrow(failure);
    when(conn.listAllDomains(0)).thenReturn(new Domain[0]).thenThrow(cleanup);

    assertThatThrownBy(this::create).isSameAs(failure).hasSuppressedException(cleanup);
    verifyNoInteractions(root, media);
    verify(base, never()).delete(anyInt());
    verify(pool, times(2)).free();
  }

  @Test
  void rollsBackOnlySuccessfullyCreatedVolumes() throws Exception {
    prepare();
    when(pool.storageVolCreateXML(anyString(), eq(0)))
        .thenReturn(root)
        .thenThrow(mock(LibvirtException.class));
    assertThatThrownBy(this::create).isInstanceOf(LibvirtException.class);
    verify(root).delete(0);
    verify(media, never()).delete(anyInt());
    verify(base, never()).delete(anyInt());
  }

  @Test
  void abortsIncompleteUploadBeforeBooting() throws Exception {
    prepare();
    doThrow(new IOException("interrupted")).when(stream).write(any());
    assertThatIOException().isThrownBy(this::create);
    var order = inOrder(stream, conn, media, root, pool);
    order.verify(stream).abort();
    order.verify(stream).free();
    order.verify(conn).listAllDomains(0);
    order.verify(media).delete(0);
    order.verify(root).delete(0);
    order.verify(media).free();
    order.verify(root).free();
    order.verify(pool).free();
    verify(conn, never()).domainCreateXML(anyString(), anyInt());
    verify(base, never()).delete(anyInt());
  }

  @Test
  void failedDefinitionRollsBackOnlyAnIdentifiedTransientGuest() throws Exception {
    prepare();
    when(conn.domainDefineXML(anyString())).thenThrow(mock(LibvirtException.class));
    assertThatThrownBy(this::create).isInstanceOf(LibvirtException.class);
    verify(live).destroy();
    verify(media).delete(0);
    verify(root).delete(0);
  }

  @Test
  void failedDefinitionKeepsAGuestThatBecamePersistent() throws Exception {
    prepare();
    var failure = mock(LibvirtException.class);
    when(conn.domainDefineXML(anyString())).thenThrow(failure);
    when(live.isPersistent()).thenReturn(0, 1);
    when(conn.listAllDomains(0)).thenReturn(new Domain[0], new Domain[] {live});

    assertThatThrownBy(this::create).isSameAs(failure);
    var order = inOrder(conn, live, media, root);
    order.verify(conn).domainDefineXML(anyString());
    order.verify(live).isPersistent();
    order.verify(live).free();
    order.verify(conn).listAllDomains(0);
    order.verify(live).free();
    order.verify(media).free();
    order.verify(root).free();
    verify(live).isActive();
    verify(live, never()).destroy();
    verify(media, never()).delete(anyInt());
    verify(root, never()).delete(anyInt());
  }

  @Test
  void ambiguousBootDoesNotDeleteDisksUnderARunningDomain() throws Exception {
    prepare();
    when(conn.listAllDomains(0)).thenReturn(new Domain[0], new Domain[] {live});
    when(conn.domainCreateXML(anyString(), eq(0))).thenThrow(mock(LibvirtException.class));
    assertThatThrownBy(this::create).isInstanceOf(LibvirtException.class);
    verify(live, never()).destroy();
    verify(media, never()).delete(anyInt());
    verify(root, never()).delete(anyInt());
  }

  @Test
  void refusesDirectUseOfAnAttachedImageInEitherDomainConfig() throws Exception {
    prepare();
    Domain existing = mock(Domain.class);
    when(conn.listAllDomains(0)).thenReturn(new Domain[] {existing});
    when(existing.isPersistent()).thenReturn(1);
    when(existing.isActive()).thenReturn(1);
    when(existing.getXMLDesc(Domain.XMLFlags.INACTIVE))
        .thenReturn(
            "<domain><disk><source file='/pool/base.qcow2'/></disk></domain>",
            "<domain><disk><backingStore><source file='/pool/base.qcow2'/></backingStore></disk></domain>");
    when(existing.getXMLDesc(0))
        .thenReturn(
            "<domain><disk><source pool='pool' volume='base.qcow2'/></disk></domain>", "<domain/>");
    assertThatIllegalStateException().isThrownBy(this::create).withMessageContaining("directly");
    assertThatIllegalStateException().isThrownBy(this::create).withMessageContaining("directly");
    create();
    verify(conn).domainDefineXML(anyString());
  }

  @Test
  void rollbackKeepsNewlySharedVolumes() throws Exception {
    prepare();
    Domain other = mock(Domain.class);
    when(other.isActive()).thenReturn(1);
    when(other.getXMLDesc(0))
        .thenReturn(
            "<domain><disk><backingStore><source file='/pool/"
                + ID
                + ".qcow2'/></backingStore></disk></domain>");
    when(conn.listAllDomains(0)).thenReturn(new Domain[0], new Domain[] {other});
    when(conn.domainCreateXML(anyString(), eq(0))).thenThrow(mock(LibvirtException.class));
    assertThatThrownBy(this::create).isInstanceOf(LibvirtException.class);
    verify(media, never()).delete(anyInt());
    verify(root, never()).delete(anyInt());
  }

  @Test
  void reportsNetworkAndInventoryConflictsBeforeVolumeReferences() throws Exception {
    prepare();
    Domain other = mock(Domain.class);
    when(other.isActive()).thenReturn(1);
    when(conn.listAllDomains(0)).thenReturn(new Domain[] {other});
    String xml =
        """
        <domain xmlns:m='%s'>
          <metadata><m:disk path='/pool/base.qcow2'/></metadata>
          <disk><source file='/pool/%s.qcow2'/></disk>
          <interface><source network='%s'/></interface>
        </domain>
        """;
    when(other.getXMLDesc(0))
        .thenReturn(
            xml.formatted(XmlUtil.MNEM_NS, ID, "lab"), xml.formatted(XmlUtil.MNEM_NS, ID, "other"));

    assertThatIllegalStateException()
        .isThrownBy(this::create)
        .withMessage("Sandbox network is shared with an ordinary VM");
    assertThatIllegalStateException()
        .isThrownBy(this::create)
        .withMessage("Sandbox image belongs to an inventory VM");
    verify(other, times(2)).free();
    verify(conn, never()).networkLookupByName(anyString());
  }

  @Test
  void refusesOrdinaryNetworkAndDetachedInventoryDisk() throws Exception {
    prepare();
    Domain other = mock(Domain.class);
    when(other.isPersistent()).thenReturn(1);
    when(conn.listAllDomains(0)).thenReturn(new Domain[] {other});
    when(other.getXMLDesc(Domain.XMLFlags.INACTIVE))
        .thenReturn(
            "<domain><devices><interface><source network='lab'/></interface></devices></domain>",
            "<domain xmlns:m='"
                + XmlUtil.MNEM_NS
                + "'><metadata><m:disk path='/pool/base.qcow2'/></metadata></domain>");
    assertThatIllegalStateException().isThrownBy(this::create).withMessageContaining("network");
    assertThatIllegalStateException()
        .isThrownBy(this::create)
        .withMessageContaining("inventory VM");
    verify(pool, never()).storageVolCreateXML(anyString(), anyInt());
  }
}
