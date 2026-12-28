package com.mnemosyne.app.model;

import com.mnemosyne.app.exception.TemplateException;
import com.mnemosyne.app.utils.XmlUtil;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Builds the libvirt domain XML for a server. */
final class ServerDomainXml {
  private final Server server;
  private final ServerXmlTemplate xml;

  ServerDomainXml(Server server) {
    this.server = server;
    this.xml = new ServerXmlTemplate(server);
  }

  String buildServerXml() {
    String tmpl = server.getTemplates().getServerTmpl();
    Document doc = ServerXmlTemplate.loadXmlTemplate(tmpl);
    xml.setElementText(doc, tmpl, "name", server.getName());
    XmlUtil.setMemory(doc, "memory", server.getRam());
    xml.setElementText(doc, tmpl, "vcpu", String.valueOf(server.getCpu()));
    if (server.getCpuMode() != null) XmlUtil.setCpuMode(doc, server.getCpuMode());
    xml.setElementTextNS(doc, "https://mnemosyne.dev/schema/v1", "serverId", server.getId());
    new ServerMetadataXml(server).appendMetadata(doc);
    setCloudInitSerial(doc);
    ServerDiskXml disks = new ServerDiskXml(server);
    disks.setDiskSource(doc);
    disks.appendExtraDisks(doc);
    setInterfaceNetwork(doc);
    return xml.documentToString(doc);
  }

  void setCloudInitSerial(Document doc) {
    NodeList entries = doc.getElementsByTagName("entry");
    for (int i = 0; i < entries.getLength(); i++) {
      Element entry = (Element) entries.item(i);
      if ("serial".equals(entry.getAttribute("name"))) {
        entry.setTextContent("ds=nocloud;s=" + server.seedUrl());
        return;
      }
    }
    throw new TemplateException(
        xml.missing(server.getTemplates().getServerTmpl(), "<sysinfo> <entry name='serial'>"));
  }

  void setInterfaceNetwork(Document doc) {
    Element iface = (Element) doc.getElementsByTagName("interface").item(0);
    if (iface == null) {
      throw new TemplateException(
          xml.missing(server.getTemplates().getServerTmpl(), "<interface>"));
    }
    Element source = (Element) iface.getElementsByTagName("source").item(0);
    if (source == null) {
      throw new TemplateException(
          xml.missing(server.getTemplates().getServerTmpl(), "<source> inside <interface>"));
    }
    source.setAttribute("network", server.getNetwork());
  }
}
