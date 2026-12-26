package com.mnemosyne.app.model;

import com.mnemosyne.app.exception.TemplateException;
import com.mnemosyne.app.exception.XmlParseException;
import com.mnemosyne.app.utils.XmlUtil;
import java.io.File;
import java.io.IOException;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/** Loads, fills and serializes XML templates for a server. */
final class ServerXmlTemplate {
  private final Server server;

  ServerXmlTemplate(Server server) {
    this.server = server;
  }

  void setElementTextNS(Document doc, String namespaceUri, String localName, String value) {
    NodeList nodes = doc.getElementsByTagNameNS(namespaceUri, localName);
    if (nodes.getLength() == 0) {
      throw new TemplateException(
          missing(
              server.getTemplates().getServerTmpl(), "<{" + namespaceUri + "}" + localName + ">"));
    }
    nodes.item(0).setTextContent(value);
  }

  /**
   * A template that cannot be filled in is a configuration error. Reporting it by name beats
   * failing later with an NPE, or defining a domain whose disk source was silently left empty.
   */
  String missing(String tmpl, String what) {
    return "Template '"
        + tmpl
        + "' has no "
        + what
        + " to fill in for server '"
        + server.getName()
        + "'";
  }

  static Document loadXmlTemplate(String path) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      // The reference templates are heavily commented. Neither the comments nor the blank lines
      // they sit in belong in the XML handed to libvirt, which discards them anyway but echoes
      // the whole document in trace logs.
      factory.setIgnoringComments(true);
      DocumentBuilder builder = factory.newDocumentBuilder();
      Document doc = builder.parse(new File(path));
      stripBlankText(doc.getDocumentElement());
      return doc;
    } catch (ParserConfigurationException | SAXException | IOException e) {
      throw new XmlParseException("Failed to load XML template: " + path, e);
    }
  }

  /**
   * Drops whitespace-only text nodes. Without this the serializer indents on top of the template's
   * own formatting and the result grows a ragged left margin with every nesting level.
   */
  private static void stripBlankText(Node node) {
    NodeList children = node.getChildNodes();
    for (int i = children.getLength() - 1; i >= 0; i--) {
      Node child = children.item(i);
      if (child.getNodeType() == Node.TEXT_NODE && child.getTextContent().isBlank()) {
        node.removeChild(child);
      } else if (child.getNodeType() == Node.ELEMENT_NODE) {
        stripBlankText(child);
      }
    }
  }

  String documentToString(Document doc) {
    return XmlUtil.serialize(doc, server.getName());
  }

  void setElementText(Document doc, String tmpl, String tag, String value) {
    Element element = (Element) doc.getElementsByTagName(tag).item(0);
    if (element == null) {
      throw new TemplateException(missing(tmpl, "<" + tag + ">"));
    }
    element.setTextContent(value);
  }
}
