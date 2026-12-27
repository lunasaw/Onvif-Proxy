package io.github.lunasaw.onvif.client;

import static io.github.lunasaw.onvif.client.EventClient.SERVICE;
import static io.github.lunasaw.onvif.client.EventClient.TYPES;
import static io.github.lunasaw.onvif.client.EventClient.WSNT;

import io.github.lunasaw.onvif.client.EventClient.EventProperties;
import io.github.lunasaw.onvif.client.EventClient.InputException;
import io.github.lunasaw.onvif.client.EventClient.LosslessNotification;
import io.github.lunasaw.onvif.client.EventClient.LosslessPullResult;
import io.github.lunasaw.onvif.client.EventClient.Rejection;
import io.github.lunasaw.onvif.client.EventClient.SimpleItem;
import io.github.lunasaw.onvif.client.EventClient.Topic;
import io.github.lunasaw.onvif.client.EventClient.TopicSegment;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Bounded decoder for the V1 SimpleItem contract. Only direct children can supply field values. */
final class EventV1Xml {
    static final String TOPICS = "http://www.onvif.org/ver10/topics";
    private static final String WSTOP = "http://docs.oasis-open.org/wsn/t-1";
    private static final String SOAP = "http://www.w3.org/2003/05/soap-envelope";
    private static final String XMLNS = "http://www.w3.org/2000/xmlns/";
    private static final String XML_SPACE = " \t\r\n";
    private static final Set<String> DIALECTS = Set.of("http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet",
        "http://docs.oasis-open.org/wsn/t-1/TopicExpression/Concrete");
    private static final Set<String> MESSAGE_FIELDS = Set.of("UtcTime", "PropertyOperation");
    private static final Set<String> ITEM_FIELDS = Set.of("Name", "Value");
    private static final String UNAVAILABLE = "LOSSLESS_INPUT_UNAVAILABLE";
    private static final String OVERSIZE = "OVERSIZE";
    private static final int MAX_TOPIC_LENGTH = 512;
    private static final int MAX_SEGMENTS = 8;
    private static final int MAX_ITEM_LENGTH = 256;
    private static final int MAX_IDENTITY_ITEMS = 64;
    private static final int MAX_DATA_ITEMS = 128;
    private static final Pattern NCNAME = Pattern.compile("[\\p{L}_][\\p{L}\\p{M}\\p{N}_.-]*");
    private static final Pattern KEY_SEPARATORS = Pattern.compile("[._\\s\\p{Zs}-]");
    private static final Pattern CREDENTIAL_VALUE = Pattern.compile(
        "(?i)[^\\s/@:]+:[^\\s/@]*@|(?:bearer|basic)\\s+\\S|(?:password|passwd|token|secret|api[_-]?key|username)\\s*=");
    private static final Pattern ASSIGNMENT = Pattern.compile("([A-Za-z0-9._-]+)\\s*[:=]");
    private static final Pattern FIELD_ASSIGNMENT = Pattern.compile("(?:^|[?&#;/])([^?&#;/=]+)=");
    private static final Set<String> CREDENTIAL_KEYS = Set.of("password", "passwd", "pwd", "secret", "token",
        "accesstoken", "refreshtoken", "authtoken", "authorization", "cookie", "credential", "credentials",
        "apikey", "accesskey", "secretkey", "privatekey", "username", "user", "bearer", "basic",
        "clientsecret", "xapikey", "xauthtoken", "xaccesstoken", "proxyauthorization", "setcookie",
        "apisecret", "xapitoken", "xauthkey", "sessiontoken", "idtoken", "secretaccesskey", "accesskeysecret",
        "apitoken", "appsecret", "bearertoken", "usernametoken", "passwordtext", "passworddigest",
        "passwordhash", "passphrase", "nonce", "binarysecuritytoken", "securitytoken", "securitytokenreference",
        "authenticationtoken");

    private EventV1Xml() {}

    static LosslessPullResult pull(Element response, int limit) {
        requireResponse(response, SERVICE, "PullMessagesResponse");
        if (limit < 1 || limit > 100) throw new InputException(UNAVAILABLE);
        var notices = new ArrayList<LosslessNotification>();
        var rejected = new ArrayList<Rejection>();
        String current = null;
        String expiry = null;
        int index = 0;
        for (var child : children(response)) {
            if (current == null && tag(child, SERVICE, "CurrentTime")) current = text(child).strip();
            else if (expiry == null && tag(child, SERVICE, "TerminationTime")) expiry = text(child).strip();
            else if (tag(child, WSNT, "NotificationMessage")) {
                if (index >= limit) throw new InputException(OVERSIZE);
                try {
                    notices.add(notification(child));
                } catch (InputException invalid) {
                    rejected.add(new Rejection(index, invalid.code()));
                }
                index++;
            } else throw new InputException(UNAVAILABLE);
        }
        return new LosslessPullResult(current == null ? "" : current, expiry == null ? "" : expiry, notices, rejected);
    }

    private static LosslessNotification notification(Element notice) {
        onlyAttributes(notice, Set.of());
        Element topic = null;
        Element wrapper = null;
        for (var child : children(notice)) {
            if (topic == null && tag(child, WSNT, "Topic")) topic = child;
            else if (wrapper == null && tag(child, WSNT, "Message")) wrapper = child;
            else if (!tag(child, WSNT, "ProducerReference") && !tag(child, WSNT, "SubscriptionReference"))
                throw new InputException(UNAVAILABLE);
        }
        if (topic == null || wrapper == null) throw new InputException(UNAVAILABLE);
        onlyAttributes(wrapper, Set.of());
        var contents = children(wrapper);
        if (contents.size() != 1 || !tag(contents.get(0), TYPES, "Message")) throw new InputException(UNAVAILABLE);
        Element message = contents.get(0);
        onlyAttributes(message, MESSAGE_FIELDS);
        List<SimpleItem> source = null, key = null, data = null;
        for (var section : children(message)) {
            if (source == null && tag(section, TYPES, "Source")) source = items(section, MAX_IDENTITY_ITEMS);
            else if (key == null && tag(section, TYPES, "Key")) key = items(section, MAX_IDENTITY_ITEMS);
            else if (data == null && tag(section, TYPES, "Data")) data = items(section, MAX_DATA_ITEMS);
            else throw new InputException(UNAVAILABLE);
        }
        return new LosslessNotification(topic(topic), attribute(message, "UtcTime"), attribute(message, "PropertyOperation"),
            source == null ? List.of() : source, key == null ? List.of() : key, data == null ? List.of() : data);
    }

    private static List<SimpleItem> items(Element section, int max) {
        onlyAttributes(section, Set.of());
        var values = new ArrayList<SimpleItem>();
        for (var item : children(section)) {
            if (values.size() == max) throw new InputException(OVERSIZE);
            if (!tag(item, TYPES, "SimpleItem") || !children(item).isEmpty()) throw new InputException(UNAVAILABLE);
            onlyAttributes(item, ITEM_FIELDS);
            String name = attribute(item, "Name");
            String value = attribute(item, "Value");
            if (name == null || name.isBlank() || value == null) throw new InputException(UNAVAILABLE);
            if (credentialKey(name)) throw new InputException("SOURCE_DRIFT");
            values.add(new SimpleItem(name, value));
        }
        return values;
    }

    private static String attribute(Element parent, String name) {
        if (!parent.hasAttribute(name)) return null;
        String value = parent.getAttribute(name);
        if (length(value) > MAX_ITEM_LENGTH) throw new InputException(OVERSIZE);
        if (value.contains("://") || containsCredential(value)) throw new InputException("SOURCE_DRIFT");
        return value;
    }

    private static boolean credentialKey(String name) {
        // Item names may carry a QName or an expanded name. A prefix cannot make an auth field safe.
        int separator = Math.max(name.lastIndexOf(':'), name.lastIndexOf('}'));
        String local = name.substring(separator + 1).toLowerCase(Locale.ROOT);
        String key = KEY_SEPARATORS.matcher(local).replaceAll("");
        return CREDENTIAL_KEYS.contains(key) || (key.startsWith("wsse") && CREDENTIAL_KEYS.contains(key.substring(4)));
    }

    private static boolean containsCredential(String value) {
        if (CREDENTIAL_VALUE.matcher(value).find()) return true;
        var assignments = ASSIGNMENT.matcher(value);
        while (assignments.find()) if (credentialKey(assignments.group(1))) return true;
        // A decoded query key may contain spaces, e.g. Password+Digest.
        var fields = FIELD_ASSIGNMENT.matcher(value);
        while (fields.find()) if (credentialKey(fields.group(1))) return true;
        return false;
    }

    private static Topic topic(Element element) {
        onlyAttributes(element, Set.of("Dialect"));
        if (element.hasAttribute("Dialect") && !DIALECTS.contains(element.getAttribute("Dialect")))
            throw new InputException(UNAVAILABLE);
        String raw = text(element);
        if (length(raw) > MAX_TOPIC_LENGTH) throw new InputException(OVERSIZE);
        String[] names = trimXmlSpace(raw).split("/", -1);
        if (names.length > MAX_SEGMENTS) throw new InputException(OVERSIZE);
        var segments = new ArrayList<TopicSegment>();
        String namespace = null;
        for (String name : names) {
            int colon = name.indexOf(':');
            String prefix = colon < 0 ? "" : name.substring(0, colon);
            String local = name.substring(colon + 1);
            if ((colon >= 0 && !NCNAME.matcher(prefix).matches()) || !NCNAME.matcher(local).matches())
                throw new InputException(UNAVAILABLE);
            if (colon >= 0) namespace = element.lookupNamespaceURI(prefix);
            else if (segments.isEmpty()) namespace = element.lookupNamespaceURI(null);
            segments.add(new TopicSegment(prefix, namespace, local));
        }
        return boundedTopic(raw, segments);
    }

    private static Topic boundedTopic(String raw, List<TopicSegment> segments) {
        if (length(raw) > MAX_TOPIC_LENGTH) throw new InputException(OVERSIZE);
        var topic = new Topic(raw, segments);
        int pathLength = length(topic.localPath());
        for (var segment : segments) {
            String uri = segment.namespaceUri();
            if (uri == null) continue;
            if (length(uri) + 1 + pathLength > MAX_TOPIC_LENGTH) throw new InputException(OVERSIZE);
            // Inspect escapes on a separate copy. The namespace identity remains the wire value.
            String decoded;
            try {
                decoded = URLDecoder.decode(uri, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException malformed) {
                throw new InputException(UNAVAILABLE);
            }
            if ((decoded.contains("://") && decoded.indexOf('@') >= 0) || containsCredential(decoded))
                throw new InputException("SOURCE_DRIFT");
        }
        return topic;
    }

    static EventProperties properties(Element response) {
        requireResponse(response, SERVICE, "GetEventPropertiesResponse");
        Element set = child(response, WSTOP, "TopicSet");
        if (set == null) throw new InputException(UNAVAILABLE);
        var tree = new TopicTree();
        for (var root : children(set)) tree.visit(root, "", List.of(), true);
        tree.confirmed.removeAll(tree.conflicts);
        return new EventProperties(tree.topics, tree.confirmed);
    }

    private static final class TopicTree {
        private final List<Topic> topics = new ArrayList<>();
        private final Set<String> confirmed = new HashSet<>();
        private final Set<String> conflicts = new HashSet<>();

        void visit(Element node, String parent, List<TopicSegment> ancestors, boolean consistent) {
            if (tag(node, TYPES, "MessageDescription")) return;
            if (ancestors.size() == MAX_SEGMENTS) throw new InputException(OVERSIZE);
            String namespace = node.getNamespaceURI();
            if (namespace == null && !ancestors.isEmpty()) namespace = ancestors.get(ancestors.size() - 1).namespaceUri();
            String prefix = node.getPrefix() == null ? "" : node.getPrefix();
            var path = new ArrayList<>(ancestors);
            path.add(new TopicSegment(prefix, namespace, node.getLocalName()));
            String raw = parent.isEmpty() ? node.getTagName() : parent + "/" + node.getTagName();
            if (length(raw) > MAX_TOPIC_LENGTH) throw new InputException(OVERSIZE);
            boolean bound = consistent && TOPICS.equals(node.lookupNamespaceURI("tns1"));
            var attributes = node.getAttributes();
            for (int i = 0; i < attributes.getLength(); i++) {
                var attribute = attributes.item(i);
                if ("topic".equals(attribute.getLocalName()) && !XMLNS.equals(attribute.getNamespaceURI())
                        && !WSTOP.equals(attribute.getNamespaceURI())) throw new InputException(UNAVAILABLE);
            }
            if (advertised(node)) {
                var topic = boundedTopic(raw, path);
                topics.add(topic);
                if (bound && TOPICS.equals(topic.namespaceUri())) confirmed.add(topic.localPath());
                else conflicts.add(topic.localPath());
            }
            for (var child : children(node)) visit(child, raw, path, bound);
        }

        private static boolean advertised(Element node) {
            if (!node.hasAttributeNS(WSTOP, "topic")) return false;
            // xs:boolean has no valid internal spaces. An invalid marker cannot hide a conflicting path.
            return switch (trimXmlSpace(node.getAttributeNS(WSTOP, "topic"))) {
                case "true", "1" -> true;
                case "false", "0" -> false;
                default -> throw new InputException(UNAVAILABLE);
            };
        }
    }

    /** A standalone DOM element is allowed. In an envelope the selected result must be the only operation. */
    static void requireResponse(Element response, String namespace, String name) {
        if (!tag(response, namespace, name)) throw new InputException(UNAVAILABLE);
        if (!(response.getParentNode() instanceof Element body)) return;
        if (!tag(body, SOAP, "Body") || children(body).size() != 1
                || !(body.getParentNode() instanceof Element root) || !tag(root, SOAP, "Envelope")
                || root != root.getOwnerDocument().getDocumentElement()) throw new InputException(UNAVAILABLE);
        var parts = children(root);
        if (parts.size() == 1 && parts.get(0) == body) return;
        if (parts.size() != 2 || !tag(parts.get(0), SOAP, "Header") || parts.get(1) != body)
            throw new InputException(UNAVAILABLE);
    }

    /** A foreign namesake cannot stand in for a field or compete with the real one. */
    static Element child(Element parent, String namespace, String localName) {
        Element found = null;
        for (var candidate : children(parent)) {
            if (!localName.equals(candidate.getLocalName())) continue;
            if (found != null || !namespace.equals(candidate.getNamespaceURI())) throw new InputException(UNAVAILABLE);
            found = candidate;
        }
        return found;
    }

    static String childText(Element parent, String namespace, String localName) {
        var value = child(parent, namespace, localName);
        return value == null ? "" : text(value).strip();
    }

    /** Only Create has a legacy Events clock pair. Renew continues to use WS-Notification. */
    static String subscriptionClockNamespace(Element response) {
        if (!tag(response, SERVICE, "CreatePullPointSubscriptionResponse")) return WSNT;
        boolean legacy = false;
        for (var part : children(response)) {
            // Reject nested lookalikes. Never use a descendant to select a namespace or a time.
            if (part.getElementsByTagNameNS("*", "CurrentTime").getLength() != 0
                    || part.getElementsByTagNameNS("*", "TerminationTime").getLength() != 0)
                throw new InputException(UNAVAILABLE);
            if (tag(part, SERVICE, "CurrentTime") || tag(part, SERVICE, "TerminationTime")) legacy = true;
        }
        return legacy ? SERVICE : WSNT;
    }

    private static void onlyAttributes(Element element, Set<String> allowed) {
        var attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attribute = attributes.item(i);
            if (!XMLNS.equals(attribute.getNamespaceURI())
                    && (attribute.getNamespaceURI() != null || !allowed.contains(attribute.getNodeName())))
                throw new InputException(UNAVAILABLE);
        }
    }

    private static boolean tag(Element element, String namespace, String localName) {
        return element != null && namespace.equals(element.getNamespaceURI()) && localName.equals(element.getLocalName());
    }

    private static List<Element> children(Element parent) {
        var result = new ArrayList<Element>();
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element) result.add(element);
            else if (child.getNodeType() != Node.COMMENT_NODE && !trimXmlSpace(child.getTextContent()).isEmpty())
                throw new InputException(UNAVAILABLE);
        }
        return result;
    }

    private static String text(Element element) {
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling())
            if (child instanceof Element) throw new InputException(UNAVAILABLE);
        return element.getTextContent();
    }

    private static String trimXmlSpace(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && XML_SPACE.indexOf(value.charAt(start)) >= 0) start++;
        while (end > start && XML_SPACE.indexOf(value.charAt(end - 1)) >= 0) end--;
        return value.substring(start, end);
    }

    private static int length(String value) {
        return value.codePointCount(0, value.length());
    }
}
