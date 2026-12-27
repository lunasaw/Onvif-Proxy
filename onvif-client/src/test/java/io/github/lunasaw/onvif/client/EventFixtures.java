package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.w3c.dom.Element;

final class EventFixtures {
    static final String TOPICS = "http://www.onvif.org/ver10/topics";
    static final String RULE = "RuleEngine/CellMotionDetector/Motion";
    static final String VIDEO = "VideoSource/MotionAlarm";
    static final String TYPES = "http://www.onvif.org/ver10/schema";
    static final String WSNT = "http://docs.oasis-open.org/wsn/b-2";
    static final String SOAP = "http://www.w3.org/2003/05/soap-envelope";
    static final String WSA = "http://www.w3.org/2005/08/addressing";
    static final String TOPIC_SET = "http://docs.oasis-open.org/wsn/t-1";
    static final String SERVICE = "http://www.onvif.org/ver10/events/wsdl";
    private static final Path CONTRACT = Path.of("../docs/contracts/device-event/v1");

    private EventFixtures() {}

    static byte[] bytes(String name) throws IOException {
        return Files.readAllBytes(CONTRACT.resolve(name + ".xml"));
    }

    static Element envelope(String name) throws IOException {
        return Xml.parse(bytes(name));
    }

    static Element response(String name) throws IOException {
        return first(first(envelope(name), SOAP, "Body"), "*", "*");
    }

    static Element first(Element root, String namespace, String name) {
        return (Element) root.getElementsByTagNameNS(namespace, name).item(0);
    }
}
