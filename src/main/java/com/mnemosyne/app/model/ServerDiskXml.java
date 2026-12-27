package com.mnemosyne.app.model;

import com.mnemosyne.app.exception.TemplateException;
import com.mnemosyne.app.utils.TargetDev;
import com.mnemosyne.app.utils.XmlUtil;
import java.util.List;
import java.util.Set;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** Builds disk elements for domain XML and live attachment. */
final class ServerDiskXml {
  private final Server server;
  private final ServerXmlTemplate xml;

  ServerDiskXml(Server server) {
    this.server = server;
    this.xml = new ServerXmlTemplate(server);
  }

  String buildExtraDiskXml(ExtraDisk disk, String targetDev, String path) {
    Document doc = ServerXmlTemplate.loadXmlTemplate(server.getTemplates().getServerTmpl());
    Element element = extraDiskElement(doc, rootDisk(doc), disk, targetDev, path);
    return XmlUtil.serializeFragment(element, server.getName());
  }

  void setDiskSource(Document doc) {
    setSourceFile(rootDisk(doc), server.getVolPath());
  }

  /** The template's root disk: the first {@code device='disk'}, so never the cdrom. */
  private Element rootDisk(Document doc) {
    NodeList disks = doc.getElementsByTagName("disk");
    for (int i = 0; i < disks.getLength(); i++) {
      Element disk = (Element) disks.item(i);
      if ("disk".equals(disk.getAttribute("device"))) return disk;
    }
    throw new TemplateException(
        xml.missing(server.getTemplates().getServerTmpl(), "<disk device='disk'>"));
  }

  private void setSourceFile(Element disk, String path) {
    Element source = (Element) disk.getElementsByTagName("source").item(0);
    if (source == null) {
      throw new TemplateException(
          xml.missing(
              server.getTemplates().getServerTmpl(), "<source> inside <disk device='disk'>"));
    }
    source.setAttribute("file", path);
  }

  /**
   * Adds the extra disks to the domain being defined, in inventory order, next to the root disk.
   *
   * <p>Target names are taken after everything the template already uses, so a template carrying a
   * cdrom or a second disk of its own cannot end up with two devices on one name.
   */
  void appendExtraDisks(Document doc) {
    if (server.getExtraDisks().isEmpty()) return;

    Element root = rootDisk(doc);
    Element devices = (Element) root.getParentNode();
    Set<String> used = XmlUtil.usedDiskTargets(doc);
    List<String> targets =
        TargetDev.allocate(
            TargetDev.prefix(targetDevOf(root)), used, server.getExtraDisks().size());

    if (targets.size() < server.getExtraDisks().size()) {
      throw new TemplateException(
          "Template '"
              + server.getTemplates().getServerTmpl()
              + "' leaves no free target device name for all "
              + server.getExtraDisks().size()
              + " extra disks of server '"
              + server.getName()
              + "'");
    }
    for (int i = 0; i < server.getExtraDisks().size(); i++) {
      ExtraDisk disk = server.getExtraDisks().get(i);
      devices.appendChild(extraDiskElement(doc, root, disk, targets.get(i), pathOf(disk)));
    }
  }

  private String pathOf(ExtraDisk disk) {
    String path = server.getExtraVolPaths().get(disk.getName());
    if (path == null || path.isBlank()) {
      throw new TemplateException(
          "No provisioned volume for extra disk '"
              + disk.getName()
              + "' of server '"
              + server.getName()
              + "'");
    }
    return path;
  }

  private static String targetDevOf(Element disk) {
    Element target = (Element) disk.getElementsByTagName("target").item(0);
    return target == null ? null : target.getAttribute("dev");
  }

  /**
   * One extra disk, built by cloning the template's root disk.
   *
   * <p>Cloning rather than generating is deliberate: whatever the operator tuned on the root disk —
   * {@code bus}, {@code discard}, {@code cache}, {@code io} — is what a data disk on the same
   * storage should have, and there is then one place in the template that decides it instead of two
   * that can drift apart.
   *
   * <p>Four things are not inherited. {@code <boot>} would put a blank disk in the boot chain.
   * {@code <address>} would collide with the root disk's, so libvirt assigns a free one. {@code
   * <backingStore>} would point the new disk at the base image. Any {@code <serial>} on the root
   * disk is replaced by the disk's name, which is what makes {@code /dev/disk/by-id/virtio-<name>}
   * appear in the guest.
   */
  private Element extraDiskElement(
      Document doc, Element prototype, ExtraDisk disk, String targetDev, String path) {

    Element element = (Element) prototype.cloneNode(true);
    removeChildren(element, "boot");
    removeChildren(element, "address");
    removeChildren(element, "backingStore");
    removeChildren(element, "serial");

    setSourceFile(element, path);

    Element target = (Element) element.getElementsByTagName("target").item(0);
    if (target == null) {
      throw new TemplateException(
          xml.missing(
              server.getTemplates().getServerTmpl(), "<target> inside <disk device='disk'>"));
    }
    target.setAttribute("dev", targetDev);

    Element serial = doc.createElement("serial");
    serial.setTextContent(disk.getName());
    element.appendChild(serial);
    return element;
  }

  private static void removeChildren(Element parent, String tag) {
    NodeList nodes = parent.getElementsByTagName(tag);
    for (int i = nodes.getLength() - 1; i >= 0; i--) {
      Node node = nodes.item(i);
      node.getParentNode().removeChild(node);
    }
  }
}
