package com.mnemosyne.app.model;

import com.mnemosyne.app.utils.XmlUtil;
import java.util.List;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Builds Mnemosyne metadata for domain creation and updates. */
final class ServerMetadataXml {
  private final Server server;

  ServerMetadataXml(Server server) {
    this.server = server;
  }

  String buildMnemosyneMetadataXml(
      List<String> ownedPaths, List<String> reusedPaths, InitMarker init) {
    return String.format(
        "<mnemosyne>"
            + "<managedBy>mnemosyne</managedBy>"
            + "<serverId>%s</serverId>"
            + "<specVersion>1</specVersion>"
            + "<disks>%s</disks>"
            + "<reused-disks>%s</reused-disks>"
            + "%s"
            + "</mnemosyne>",
        server.getId(),
        volumeElements("disk", ownedPaths),
        volumeElements("volume", reusedPaths),
        init == null ? "" : init.toXml());
  }

  private static String volumeElements(String tag, List<String> paths) {
    StringBuilder xml = new StringBuilder();
    for (String path : paths) {
      xml.append("<%s path='%s'/>".formatted(tag, XmlUtil.escapeAttribute(path)));
    }
    return xml.toString();
  }

  /**
   * Records the volumes this VM is created with next to {@code serverId}: the ones Mnemosyne
   * created in {@code <mnem:disks>}, the ones it found in the pool in {@code <mnem:reused-disks>} —
   * and its {@code <mnem:init>}, pending, so the domain never exists without one. Built here rather
   * than taken from the template, so a customised template needs no new element.
   *
   * <p>A reused volume is a {@code <mnem:volume>}, not a {@code <mnem:disk>}, on purpose: a build
   * from before this record looks up every {@code <mnem:disk>} in the metadata, and would take a
   * reused volume for one of its own and delete it.
   */
  void appendMetadata(Document doc) {
    String ns = "https://mnemosyne.dev/schema/v1";
    Node meta = doc.getElementsByTagNameNS(ns, "serverId").item(0).getParentNode();
    meta.appendChild(pathList(doc, ns, "mnem:disks", "mnem:disk", server.ownedPaths()));
    meta.appendChild(
        pathList(
            doc, ns, "mnem:reused-disks", "mnem:volume", List.copyOf(server.getReusedVolPaths())));
    meta.appendChild(initElement(doc, ns));
  }

  /** {@code <mnem:init state='pending' ...>}, in the XML the domain is defined with. */
  private Element initElement(Document doc, String ns) {
    InitMarker marker = server.requireInit();
    Element element = doc.createElementNS(ns, "mnem:init");
    element.setAttribute("state", marker.state());
    element.setAttribute("token", marker.token());
    if (marker.created() != null) element.setAttribute("created", marker.created());
    return element;
  }

  private static Element pathList(
      Document doc, String ns, String listTag, String itemTag, List<String> paths) {
    Element list = doc.createElementNS(ns, listTag);
    for (String path : paths) {
      Element item = doc.createElementNS(ns, itemTag);
      item.setAttribute("path", path);
      list.appendChild(item);
    }
    return list;
  }
}
