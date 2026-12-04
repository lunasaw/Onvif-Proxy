package io.github.lunasaw.onvif.client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

final class Xml {
    private Xml() {}

    static Element parse(byte[] bytes) throws IOException {
        try {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
            return parser.parse(new ByteArrayInputStream(bytes)).getDocumentElement();
        } catch (ParserConfigurationException | SAXException error) {
            throw new IOException("Invalid ONVIF XML response", error);
        }
    }

    static List<Element> elements(Element root, String namespace, String name, int maximum) {
        if (root == null) return List.of();
        var elements = root.getElementsByTagNameNS(namespace, name);
        var result = new ArrayList<Element>(Math.min(maximum, elements.getLength()));
        for (int i = 0; i < Math.min(maximum, elements.getLength()); i++) result.add((Element) elements.item(i));
        return result;
    }

    static Element first(Element root, String ns, String name) {
        if (root == null) return null;
        return (Element) root.getElementsByTagNameNS(ns, name).item(0);
    }

    static String text(Element root, String name) {
        var element = first(root, "*", name);
        return element == null ? "" : element.getTextContent().strip();
    }

    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
