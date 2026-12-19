package io.github.lunasaw.onvif.server;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

final class OnvifWire {
    static final int MAX_XML = 64 * 1024;
    static final String S = "http://www.w3.org/2003/05/soap-envelope";
    static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl";
    static final String MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    static final String MEDIA2 = "http://www.onvif.org/ver20/media/wsdl";
    static final String IMAGING = "http://www.onvif.org/ver20/imaging/wsdl";
    static final String PTZ = "http://www.onvif.org/ver20/ptz/wsdl";
    static final String EVENTS = "http://www.onvif.org/ver10/events/wsdl";
    static final String WSN = "http://docs.oasis-open.org/wsn/b-2";
    static final String TOPIC = "http://www.onvif.org/ver10/topics";
    static final String RECORDING = "http://www.onvif.org/ver10/recording/wsdl";
    static final String SEARCH = "http://www.onvif.org/ver10/search/wsdl";
    static final String REPLAY = "http://www.onvif.org/ver10/replay/wsdl";
    static final String TYPES = "http://www.onvif.org/ver10/schema";
    static final String WSSE = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd";
    static final String WSU = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd";
    static final String DIGEST = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest";
    static final String DISCOVERY = "http://schemas.xmlsoap.org/ws/2005/04/discovery";
    static final String DISCOVERY11 = "http://docs.oasis-open.org/ws-dd/ns/discovery/2009/01";
    static final String WSA = "http://schemas.xmlsoap.org/ws/2004/08/addressing";
    static final String WSA10 = "http://www.w3.org/2005/08/addressing";

    private OnvifWire() {}

    static Element parse(byte[] bytes) throws IOException, SAXException {
        if (bytes.length == 0 || bytes.length > MAX_XML) throw new IOException("XML payload is empty or too large");
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler());
            return builder.parse(new ByteArrayInputStream(bytes)).getDocumentElement();
        } catch (ParserConfigurationException ex) {
            throw new IllegalStateException("Secure XML parser unavailable", ex);
        }
    }

    static boolean tag(Element element, String ns, String name) {
        return element != null && ns.equals(element.getNamespaceURI()) && name.equals(element.getLocalName());
    }

    static Element child(Element parent, String ns, String name) {
        if (parent != null) {
            for (Node item = parent.getFirstChild(); item != null; item = item.getNextSibling()) {
                if (item instanceof Element element && tag(element, ns, name)) return element;
            }
        }
        return null;
    }

    static Element operation(Element envelope) {
        Element container = child(envelope, S, "Body");
        Element operation = null;
        if (tag(envelope, S, "Envelope") && container != null) {
            for (Node item = container.getFirstChild(); item != null; item = item.getNextSibling()) {
                if (item instanceof Element element) {
                    if (operation != null) return null;
                    operation = element;
                }
            }
        }
        return operation;
    }

    static String value(Element parent, String ns, String name) {
        Element element = child(parent, ns, name);
        return element == null ? "" : element.getTextContent();
    }

    static byte[] xml(String message) { return message.getBytes(StandardCharsets.UTF_8); }

    static String envelope(String body) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"" + S + "\" xmlns:tds=\"" + DEVICE
            + "\" xmlns:tr2=\"" + MEDIA2 + "\" xmlns:timg=\"" + IMAGING + "\" xmlns:trt=\"" + MEDIA + "\" xmlns:tt=\"" + TYPES + "\" xmlns:tptz=\"" + PTZ
            + "\" xmlns:tev=\"" + EVENTS + "\" xmlns:wsnt=\"" + WSN + "\" xmlns:wsa=\"" + WSA10
            + "\" xmlns:tns1=\"" + TOPIC + "\" xmlns:trc=\"" + RECORDING + "\" xmlns:trp=\"" + REPLAY + "\" xmlns:tse=\"" + SEARCH + "\"><s:Body>" + body + "</s:Body></s:Envelope>";
    }

    record Reply(int status, String body) {}

    static Reply success(String body) { return new Reply(200, body); }

    static Reply fault(int status, String reason) {
        return new Reply(status, "<s:Fault><s:Code><s:Value>s:Sender</s:Value></s:Code>"
            + "<s:Reason><s:Text xml:lang=\"en\">" + esc(reason) + "</s:Text></s:Reason></s:Fault>");
    }

    static String element(String tag, String value) { return "<" + tag + ">" + esc(value) + "</" + tag + ">"; }

    static String esc(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;");
    }

    static boolean equal(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static String passwordDigest(byte[] nonce, String created, String password) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-1"); // ONVIF UsernameToken PasswordDigest formula.
            sha.update(nonce);
            sha.update(created.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(sha.digest(password.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String json(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }
}
