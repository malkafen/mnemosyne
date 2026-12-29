package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.model.CpuMode;
import com.mnemosyne.app.model.Sandbox;
import com.mnemosyne.app.utils.XmlUtil;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import javax.xml.xpath.XPathFactory;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.libvirt.Network;
import org.libvirt.StoragePool;
import org.libvirt.StorageVol;
import org.libvirt.Stream;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Creates persistent sandbox domains with new volumes in a directory pool. */
record Provisioner(Connect connection, String pool, String network, CpuMode cpuMode) {

  /** Boots a fresh guest using an immutable qcow2 base. The caller handles SSH readiness. */
  public void create(Seed seed, String metadataXml, String baseImage, SandboxProfile.Specs specs)
      throws Exception {
    String id = seed.id();
    int cpu = specs.cpu(), ram = specs.ram(), disk = specs.disk();
    if (cpu < 1 || ram < 256 || disk < 1)
      throw new IllegalArgumentException("Invalid sandbox resources");
    var metadata = XmlUtil.parse(metadataXml).getDocumentElement();
    var managers = metadata.getElementsByTagNameNS(XmlUtil.MNEM_NS, "managedBy");
    var ids = metadata.getElementsByTagNameNS(XmlUtil.MNEM_NS, "serverId");
    if (!metadata.getNodeName().equals("metadata")
        || managers.getLength() != 1
        || !Sandbox.MANAGED_BY.equals(managers.item(0).getTextContent())
        || ids.getLength() != 1
        || !id.equals(ids.item(0).getTextContent())) {
      throw new IllegalArgumentException("Expected matching sandbox ownership metadata");
    }
    if (baseImage.matches("sb-[0-9a-f]{32}.*")) {
      throw new IllegalArgumentException("A sandbox volume cannot be a base image");
    }
    String uuid = id.substring(3).replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5");
    preflight(id, uuid, baseImage, disk);
    StoragePool storage = connection.storagePoolLookupByName(pool);
    try {
      storage.refresh(0);
      ensureNew(storage, id);
      String backing = basePath(storage, baseImage, disk);
      provision(storage, new GuestSpec(seed, uuid, metadataXml, specs), backing);
    } finally {
      storage.free();
    }
  }

  void preflight(String id, String uuid, String baseImage, int disk) throws Exception {
    requireAvailable(id, uuid, baseImage);
    Network net = connection.networkLookupByName(network);
    try {
      if (net.isActive() != 1)
        throw new IllegalStateException("Sandbox network is inactive: " + network);
    } finally {
      net.free();
    }
    StoragePool storage = connection.storagePoolLookupByName(pool);
    try {
      if (storage.isActive() != 1
          || !"dir"
              .equals(
                  XmlUtil.parse(storage.getXMLDesc(0)).getDocumentElement().getAttribute("type"))) {
        throw new IllegalStateException("Sandbox pool must be an active directory pool: " + pool);
      }
      ensureNew(storage, id);
      basePath(storage, baseImage, disk);
    } finally {
      storage.free();
    }
  }

  private static void ensureNew(StoragePool storage, String id) throws Exception {
    List<String> volumes = List.of(storage.listVolumes());
    if (volumes.contains(id + ".qcow2") || volumes.contains(id + "-seed.iso"))
      throw new IllegalStateException("Sandbox volumes already exist: " + id);
  }

  private static String basePath(StoragePool pool, String image, int disk) throws Exception {
    StorageVol base = pool.storageVolLookupByName(image);
    try {
      var xml = XmlUtil.parse(base.getXMLDesc(0));
      String format =
          XPathFactory.newInstance().newXPath().evaluate("/volume/target/format/@type", xml);
      if (!"qcow2".equals(format) || !Path.of(base.getPath()).isAbsolute()) {
        throw new IllegalArgumentException("Sandbox image must be a qcow2 file: " + image);
      }
      if (base.getInfo().capacity > (long) disk << 30) {
        throw new IllegalArgumentException("Increase disk size to fit image " + image);
      }
      return base.getPath();
    } finally {
      base.free();
    }
  }

  private void requireAvailable(String id, String uuid, String image) throws Exception {
    Domain[] domains = connection.listAllDomains(0);
    try {
      for (Domain domain : domains) {
        if (id.equals(domain.getName()) || uuid.equals(domain.getUUIDString())) {
          throw new IllegalStateException("Sandbox name or UUID already in use: " + id);
        }
        if (domain.isPersistent() == 1)
          checkDisks(domain.getXMLDesc(Domain.XMLFlags.INACTIVE), id, image);
        if (domain.isActive() == 1) checkDisks(domain.getXMLDesc(0), id, image);
      }
    } finally {
      for (Domain domain : domains) domain.free();
    }
  }

  private void checkDisks(String xml, String id, String image) throws Exception {
    var doc = XmlUtil.parse(xml);
    var sources = doc.getElementsByTagName("source");
    if (image != null) {
      checkNetwork(doc, sources);
      var recorded = doc.getElementsByTagNameNS(XmlUtil.MNEM_NS, "*");
      for (int i = 0; i < recorded.getLength(); i++)
        if (((Element) recorded.item(i)).getAttribute("path").endsWith("/" + image))
          throw new IllegalStateException("Sandbox image belongs to an inventory VM");
    }
    for (int i = 0; i < sources.getLength(); i++) {
      checkSource((Element) sources.item(i), id, image);
    }
  }

  private void checkNetwork(Document doc, NodeList sources) {
    var manager = doc.getElementsByTagNameNS(XmlUtil.MNEM_NS, "managedBy");
    if (manager.getLength() != 1 || !Sandbox.MANAGED_BY.equals(manager.item(0).getTextContent())) {
      for (int i = 0; i < sources.getLength(); i++)
        if (network.equals(((Element) sources.item(i)).getAttribute("network")))
          throw new IllegalStateException("Sandbox network is shared with an ordinary VM");
    }
  }

  private static void checkSource(Element source, String id, String image) {
    var attrs = source.getAttributes();
    for (int j = 0; j < attrs.getLength(); j++) {
      String value = attrs.item(j).getNodeValue();
      if (value.contains(id + ".qcow2") || value.contains(id + "-seed.iso")) {
        throw new IllegalStateException("Another domain references a sandbox volume: " + id);
      }
      // Multiple overlays may share a backing store, but a live root disk is never a base.
      if (image != null
          && "disk".equals(source.getParentNode().getNodeName())
          && (value.equals(image) || value.endsWith("/" + image))) {
        throw new IllegalStateException(
            "Sandbox image attached directly to another domain: " + image);
      }
    }
  }

  private record GuestSpec(
      Seed seed, String uuid, String metadata, SandboxProfile.Specs resources) {}

  private void provision(StoragePool storage, GuestSpec guest, String backing) throws Exception {
    byte[] iso = guest.seed().iso();
    String id = guest.seed().id();
    StorageVol root = null;
    StorageVol media = null;
    try {
      root = storage.storageVolCreateXML(rootXml(id, guest.resources().disk(), backing), 0);
      media = storage.storageVolCreateXML(seedXml(id, iso.length), 0);
      upload(media, iso);
      String xml = domainXml(guest, root.getPath(), media.getPath());
      boot(id, guest.uuid(), xml);
    } catch (Exception failure) {
      // The remote create/define may have succeeded even if the reply was lost.
      try {
        requireAvailable(id, guest.uuid(), null);
        if (media != null) media.delete(0);
        if (root != null) root.delete(0);
      } catch (Exception cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    } finally {
      if (media != null) media.free();
      if (root != null) root.free();
    }
  }

  private static String rootXml(String id, int disk, String backing) {
    return """
        <volume><name>%s.qcow2</name>
          <capacity unit='GiB'>%s</capacity><allocation>0</allocation>
          <target><format type='qcow2'/></target>
          <backingStore><path>%s</path><format type='qcow2'/></backingStore>
        </volume>
        """
        .formatted(id, disk, XmlUtil.escapeAttribute(backing));
  }

  private static String seedXml(String id, int size) {
    return """
        <volume><name>%s-seed.iso</name><capacity>%s</capacity>
          <target><format type='raw'/></target>
        </volume>
        """
        .formatted(id, size);
  }

  private void upload(StorageVol volume, byte[] iso) throws Exception {
    Stream stream = connection.streamNew(0);
    try {
      volume.upload(stream, 0, iso.length, 0);
      ByteBuffer data = ByteBuffer.wrap(iso);
      while (data.hasRemaining()) {
        if (stream.write(data) <= 0) throw new IOException("Sandbox seed upload stalled");
      }
      stream.finish();
    } catch (Exception failure) {
      try {
        stream.abort();
      } catch (LibvirtException abort) {
        failure.addSuppressed(abort);
      }
      throw failure;
    } finally {
      stream.free();
    }
  }

  private void boot(String id, String uuid, String xml) throws LibvirtException {
    // Define alone can replace an existing persistent domain. Reserve the running identity first.
    Domain live = connection.domainCreateXML(xml, 0);
    try {
      if (!id.equals(live.getName())
          || !uuid.equals(live.getUUIDString())
          || live.isActive() != 1
          || live.isPersistent() != 0) {
        throw new IllegalStateException("Unexpected domain identity, refusing to persist " + id);
      }
      persist(live, xml);
    } finally {
      live.free();
    }
  }

  private void persist(Domain live, String xml) throws LibvirtException {
    try {
      connection.domainDefineXML(xml).free();
    } catch (LibvirtException failure) {
      try {
        if (live.isPersistent() == 0 && live.isActive() == 1) live.destroy();
      } catch (LibvirtException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private String domainXml(GuestSpec guest, String root, String iso) {
    return """
        <domain type='kvm'>
          <name>%s</name><uuid>%s</uuid>
          %s
          <memory unit='MiB'>%s</memory><vcpu>%s</vcpu>
          <os><type arch='x86_64' machine='q35'>hvm</type><boot dev='hd'/></os>
          <features><acpi/><apic/></features>
          <cpu mode='%s'/>
          <clock offset='utc'><timer name='rtc' tickpolicy='catchup'/><timer name='pit' tickpolicy='delay'/><timer name='hpet' present='no'/></clock>
          <devices>
            <disk type='file' device='disk'>
              <driver name='qemu' type='qcow2' discard='unmap'/>
              <source file='%s'/><target dev='vda' bus='virtio'/>
            </disk>
            <disk type='file' device='disk'>
              <driver name='qemu' type='raw'/>
              <source file='%s'/><target dev='vdb' bus='virtio'/><readonly/>
            </disk>
            <interface type='network'>
              <mac address='%s'/><source network='%s'/><model type='virtio'/>
            </interface>
            <video><model type='vga'/></video>
            <console type='pty'><target type='serial' port='0'/></console>
            <rng model='virtio'><backend model='random'>/dev/urandom</backend></rng>
          </devices>
        </domain>
        """
        .formatted(
            guest.seed().id(),
            guest.uuid(),
            guest.metadata(),
            guest.resources().ram(),
            guest.resources().cpu(),
            cpuMode.value(),
            XmlUtil.escapeAttribute(root),
            XmlUtil.escapeAttribute(iso),
            guest.seed().mac(),
            XmlUtil.escapeAttribute(network));
  }
}
