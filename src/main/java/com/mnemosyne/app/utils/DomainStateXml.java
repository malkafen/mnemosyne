package com.mnemosyne.app.utils;

import static com.mnemosyne.app.utils.XmlUtil.KIB_PER_MIB;
import static com.mnemosyne.app.utils.XmlUtil.MNEM_NS;
import static com.mnemosyne.app.utils.XmlUtil.childText;
import static com.mnemosyne.app.utils.XmlUtil.clean;
import static com.mnemosyne.app.utils.XmlUtil.directChild;
import static com.mnemosyne.app.utils.XmlUtil.diskSource;
import static com.mnemosyne.app.utils.XmlUtil.firstText;

import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.DomainState.Disk;
import com.mnemosyne.app.model.InitMarker;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

final class DomainStateXml {

  private DomainStateXml() {}

  static DomainState read(Document doc) {
    String name = firstText(doc, "name");
    int cpu = Integer.parseInt(firstText(doc, "vcpu").trim());
    Element cpuElement = directChild(doc.getDocumentElement(), "cpu");
    String cpuMode = cpuElement == null ? null : attr(cpuElement, "mode");
    long ram = Long.parseLong(firstText(doc, "memory").trim()) / KIB_PER_MIB;

    Element meta = firstNS(doc, MNEM_NS, "mnemosyne");
    if (meta == null) {
      return withoutMetadata(name, cpu, cpuMode, ram, disks(doc));
    }

    // <mnem:disks> lists the volumes Mnemosyne created; only those go when the domain does.
    Set<String> owned = paths(meta, "disk");
    // <mnem:reused-disks> lists the volumes it found in the pool and attached. A path on both
    // lists is taken as reused: of the two mistakes, keeping a volume is the one that can be
    // undone.
    Set<String> reused = paths(meta, "volume");
    owned.removeAll(reused);
    List<Disk> disks =
        disks(doc).stream().map(d -> owned.contains(d.path()) ? d.markOwned() : d).toList();
    List<String> attached = disks.stream().map(Disk::path).toList();
    List<String> detached = owned.stream().filter(p -> !attached.contains(p)).toList();
    Element uuid = directChild(doc.getDocumentElement(), "uuid");

    return new DomainState(
        name,
        cpu,
        cpuMode,
        ram,
        textNS(meta, MNEM_NS, "serverId"),
        textNS(meta, MNEM_NS, "specVersion"),
        textNS(meta, MNEM_NS, "managedBy"),
        disks,
        false,
        false,
        detached,
        List.copyOf(reused),
        init(meta),
        uuid == null ? null : clean(uuid.getTextContent()));
  }

  private static DomainState withoutMetadata(
      String name, int cpu, String cpuMode, long ram, List<Disk> disks) {
    return new DomainState(
        name, cpu, cpuMode, ram, null, null, null, disks, false, false, List.of(), List.of(), null,
        null);
  }

  /**
   * The {@code <mnem:init>} marker as the metadata holds it, or null when there is none. Nothing is
   * validated here: an unknown state is the plan's to refuse, and it can only name it if it gets
   * it.
   */
  private static InitMarker init(Element meta) {
    NodeList nodes = meta.getElementsByTagNameNS(MNEM_NS, "init");
    if (nodes.getLength() == 0) return null;
    Element e = (Element) nodes.item(0);
    return new InitMarker(
        attr(e, "state"), attr(e, "token"), attr(e, "created"), attr(e, "finished"));
  }

  /** An attribute's value, or null when it is absent — DOM itself answers with an empty string. */
  private static String attr(Element e, String name) {
    return e.hasAttribute(name) ? e.getAttribute(name) : null;
  }

  /** The {@code path} attributes of every {@code <mnem:tag>} under the metadata element. */
  private static Set<String> paths(Element meta, String tag) {
    Set<String> paths = new LinkedHashSet<>();
    NodeList listed = meta.getElementsByTagNameNS(MNEM_NS, tag);
    for (int i = 0; i < listed.getLength(); i++)
      paths.add(((Element) listed.item(i)).getAttribute("path"));
    return paths;
  }

  private static Element firstNS(Document doc, String ns, String localName) {
    NodeList nodes = doc.getElementsByTagNameNS(ns, localName);
    return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
  }

  private static String textNS(Element scope, String ns, String localName) {
    NodeList nodes = scope.getElementsByTagNameNS(ns, localName);
    return nodes.getLength() == 0 ? null : clean(nodes.item(0).getTextContent());
  }

  static List<Disk> disks(Document doc) {
    List<Disk> found = new ArrayList<>();
    NodeList disks = doc.getElementsByTagName("disk");
    for (int i = 0; i < disks.getLength(); i++) {
      Element disk = (Element) disks.item(i);
      if (!"disk".equals(disk.getAttribute("device"))) {
        continue;
      }
      Element source = diskSource(disk);
      if (source == null) {
        continue;
      }
      String file = source.getAttribute("file");
      if (file.isBlank()) {
        continue;
      }
      found.add(new Disk(targetDev(disk), file, childText(disk, "serial")));
    }
    return found;
  }

  static Set<String> usedDiskTargets(Document doc) {
    Set<String> used = new LinkedHashSet<>();
    NodeList disks = doc.getElementsByTagName("disk");
    for (int i = 0; i < disks.getLength(); i++) {
      String dev = targetDev((Element) disks.item(i));
      if (dev != null) used.add(dev);
    }
    return used;
  }

  /** {@code <target dev='...'/>} of one disk element, or null when the template leaves it out. */
  private static String targetDev(Element disk) {
    Element target = (Element) disk.getElementsByTagName("target").item(0);
    if (target == null) return null;
    return clean(target.getAttribute("dev"));
  }
}
