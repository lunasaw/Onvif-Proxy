package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.w3c.dom.Element;

/** ONVIF PullPoint lifecycle; no background polling or automatic retry is added to a caller's request. */
public final class EventClient {
    public static final String SERVICE = "http://www.onvif.org/ver10/events/wsdl";
    static final String WSNT = "http://docs.oasis-open.org/wsn/b-2";
    private static final String WSA = "http://www.w3.org/2005/08/addressing";
    static final String TYPES = "http://www.onvif.org/ver10/schema";
    private final OnvifClient transport;
    private final URI endpoint;

    public record Subscription(URI endpoint, String currentTime, String terminationTime) {}
    public record Notification(String topic, String utc, Map<String,String> data) {}
    public record PullResult(String currentTime, String terminationTime, List<Notification> notifications) {}
    /** Keep Source and Key separate from Data, even if they use the same item name. */
    public record DetailedNotification(String topic, String utc, String propertyOperation,
                                       Map<String,String> source, Map<String,String> key, Map<String,String> data) {}
    public record DetailedPullResult(String currentTime, String terminationTime, List<DetailedNotification> notifications) {}

    /** One raw XML attribute pair. Equal pairs remain separate list entries. */
    public record SimpleItem(String name, String value) {
        @Override public String toString() { return "SimpleItem[redacted]"; }
    }

    /** Empty prefix means unqualified. An unresolved namespace is null, never a guessed URI. */
    public record TopicSegment(String prefix, String namespaceUri, String localName) {
        @Override public String toString() { return "TopicSegment[redacted]"; }
    }

    public record Topic(String raw, List<TopicSegment> segments) {
        public Topic { segments = List.copyOf(segments); }

        public String localPath() {
            return segments.stream().map(TopicSegment::localName).collect(Collectors.joining("/"));
        }

        /** Return a common URI only if all segments have that exact, resolved URI. */
        public String namespaceUri() {
            String uri = segments.isEmpty() ? null : segments.get(0).namespaceUri();
            return uri != null && segments.stream().allMatch(s -> uri.equals(s.namespaceUri())) ? uri : null;
        }

        @Override public String toString() { return "Topic[segments=" + segments.size() + "]"; }
    }

    /** The application binds the result of this call to one device and one subscription generation. */
    public record EventProperties(List<Topic> topics, Set<String> confirmedTns1Paths) {
        public EventProperties {
            topics = List.copyOf(topics);
            confirmedTns1Paths = Set.copyOf(confirmedTns1Paths);
        }
        /** A list of topics alone supplies no evidence of an XML prefix binding. */
        public EventProperties(List<Topic> topics) { this(topics, Set.of()); }

        public boolean supports(String namespaceUri, String localPath) {
            return namespaceUri != null && topics.stream().anyMatch(t ->
                namespaceUri.equals(t.namespaceUri()) && t.localPath().equals(localPath));
        }

        public Topic resolve(Topic topic) {
            String path = topic.localPath();
            if (!confirmedTns1Paths.contains(path) || !supports(EventV1Xml.TOPICS, path)) return topic;
            var resolved = new ArrayList<TopicSegment>();
            String previous = null;
            for (var part : topic.segments()) {
                String uri = part.namespaceUri();
                if (uri == null && "tns1".equals(part.prefix())) uri = EventV1Xml.TOPICS;
                if (uri == null && part.prefix().isEmpty()) uri = previous;
                resolved.add(new TopicSegment(part.prefix(), uri, part.localName()));
                previous = uri;
            }
            return new Topic(topic.raw(), resolved);
        }

        @Override public String toString() { return "EventProperties[topics=" + topics.size() + "]"; }
    }

    /** Raw properties and optional device extensions. Their presence does not establish trust. */
    public record LosslessNotification(Topic topic, String utc, String propertyOperation,
                                       List<SimpleItem> source, List<SimpleItem> key, List<SimpleItem> data) {
        private static final Set<String> METADATA = Set.of("NotificationId", "NotificationScope",
            "EventId", "CorrelationScope", "Sequence", "SequenceScope");

        public LosslessNotification {
            source = List.copyOf(source);
            key = List.copyOf(key);
            data = List.copyOf(data);
        }

        public String sourceNotificationId() { return unique("NotificationId"); }
        public String sourceNotificationScope() { return unique("NotificationScope"); }
        public String sourceEventId() { return unique("EventId"); }
        public String correlationScope() { return unique("CorrelationScope"); }
        public String sourceSequence() { return unique("Sequence"); }
        public String sequenceScope() { return unique("SequenceScope"); }

        /** Duplicate extension items are retained, but must never be used as unambiguous identifiers. */
        public boolean hasAmbiguousMetadata() {
            return METADATA.stream().anyMatch(name ->
                data.stream().filter(item -> name.equals(item.name())).limit(2).count() > 1);
        }

        private String unique(String name) {
            SimpleItem found = null;
            for (var item : data) {
                if (!name.equals(item.name())) continue;
                if (found != null) return null;
                found = item;
            }
            return found == null ? null : found.value();
        }

        @Override public String toString() { return "LosslessNotification[redacted]"; }
    }

    /** Zero-based wire index and a safe reason. Rejected notices are never partially returned. */
    public record Rejection(int index, String code) {}

    public record LosslessPullResult(String currentTime, String terminationTime,
                                     List<LosslessNotification> notifications, List<Rejection> rejections) {
        public LosslessPullResult {
            notifications = List.copyOf(notifications);
            rejections = List.copyOf(rejections);
        }

        @Override public String toString() {
            return "LosslessPullResult[notifications=" + notifications.size() + ", rejections=" + rejections + "]";
        }
    }

    /** A whole response failed validation, e.g. more notifications than the requested limit. */
    public static final class InputException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        InputException(String code) { super(code); }
        public String code() { return getMessage(); }
    }

    public EventClient(OnvifClient transport, URI endpoint) {
        this.transport = Objects.requireNonNull(transport);
        this.endpoint = Objects.requireNonNull(endpoint);
    }

    public Subscription subscribe(Duration duration, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        return subscribe(duration, List.of(), null, auth);
    }

    /** Optional ONVIF ConcreteSet paths and exact VideoSourceConfigurationToken selection. */
    public Subscription subscribe(Duration duration, List<String> topics, String source, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        var filter = new StringBuilder();
        if (!topics.isEmpty()) {
            if (topics.size() > 32 || topics.stream().anyMatch(t -> t == null || t.length() > 200
                    || !t.matches("[A-Za-z_][A-Za-z0-9_.-]*(/[A-Za-z_][A-Za-z0-9_.-]*)*")))
                throw new IllegalArgumentException("Invalid ONVIF topic path");
            filter.append("<wsnt:TopicExpression xmlns:tns1=\"http://www.onvif.org/ver10/topics\" "
                + "Dialect=\"http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet\">tns1:")
                .append(String.join("|tns1:", topics)).append("</wsnt:TopicExpression>");
        }
        if (source != null) {
            if (!source.matches("[A-Za-z0-9_.-]{1,80}")) throw new IllegalArgumentException("Invalid source token");
            filter.append("<wsnt:MessageContent Dialect=\"http://www.onvif.org/ver10/tev/messageContentFilter/ItemFilter\">"
                + "boolean(//tt:SimpleItem[@Name='VideoSourceConfigurationToken' and @Value='")
                .append(source).append("'])</wsnt:MessageContent>");
        }
        String selection = filter.isEmpty() ? "" : "<m:Filter xmlns:wsnt=\"" + WSNT + "\" xmlns:tt=\"" + TYPES
            + "\">" + filter + "</m:Filter>";
        var response = lifecycle(endpoint,SERVICE,"CreatePullPointSubscription",
            selection + field("InitialTerminationTime",validDuration(duration,3600)),auth);
        try {
            Element ref = EventV1Xml.child(response, SERVICE, "SubscriptionReference");
            if (ref == null) throw new OnvifClient.OnvifException(200, "Missing ONVIF subscription reference");
            if (Xml.first(ref, WSA, "ReferenceParameters") != null) {
                throw new OnvifClient.OnvifException(200,"This release does not support WS-Addressing reference parameters");
            }
            String address = EventV1Xml.childText(ref, WSA, "Address");
            return subscription(OnvifClient.vettedMediaEndpoint(endpoint, address), response);
        } catch (IllegalArgumentException invalid) {
            throw new OnvifClient.OnvifException(200, "Invalid ONVIF subscription reference");
        }
    }

    public PullResult pull(Subscription subscription, Duration wait, int limit, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        DetailedPullResult result = pullDetailed(subscription,wait,limit,auth);
        return new PullResult(result.currentTime(), result.terminationTime(), result.notifications().stream()
            .map(n -> new Notification(n.topic(), n.utc(), n.data())).toList());
    }

    public DetailedPullResult pullDetailed(Subscription subscription, Duration wait, int limit, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        return decodePullMessages(requestPull(subscription, wait, limit, auth), limit);
    }

    private Element requestPull(Subscription subscription, Duration wait, int limit, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Message limit must be between 1 and 100");
        return invoke(target(subscription), SERVICE, "PullMessages",
            field("Timeout", validDuration(wait, 20)) + field("MessageLimit", Integer.toString(limit)), auth);
    }

    /** Fetch the advertised topic tree at the Events endpoint without creating a subscription. */
    public EventProperties getEventProperties(OnvifClient.Credentials auth) throws IOException, InterruptedException {
        return decodeEventProperties(invoke(endpoint, SERVICE, "GetEventProperties", "", auth));
    }

    /** Decode the namespace-aware GetEventPropertiesResponse element in its original XML context. */
    public static EventProperties decodeEventProperties(Element response) {
        return EventV1Xml.properties(response);
    }

    /** Fetch one bounded batch. Callers must inspect rejections as well as notifications. */
    public LosslessPullResult pullLosslessV1(Subscription subscription, Duration wait, int limit,
                                              OnvifClient.Credentials auth) throws IOException, InterruptedException {
        return decodePullMessagesV1(requestPull(subscription, wait, limit, auth), limit);
    }

    /** Decode the namespace-aware PullMessagesResponse element without losing duplicate SimpleItems. */
    public static LosslessPullResult decodePullMessagesV1(Element response, int limit) {
        return EventV1Xml.pull(response, limit);
    }

    /** Decode a DOM response from an existing SOAP transport without making a network call. */
    public static DetailedPullResult decodePullMessages(Element response, int limit) {
        if (limit < 1 || limit > 100 || response == null || !SERVICE.equals(response.getNamespaceURI())
                || !"PullMessagesResponse".equals(response.getLocalName()))
            throw new IllegalArgumentException("Invalid PullMessages response or message limit");
        var notices = new ArrayList<DetailedNotification>();
        for (var item : Xml.elements(response,WSNT,"NotificationMessage",limit)) {
            var message = Xml.first(item,TYPES,"Message");
            notices.add(new DetailedNotification(Xml.text(item,"Topic"),message == null ? "" : message.getAttribute("UtcTime"),
                message == null ? "" : message.getAttribute("PropertyOperation"),
                items(message,"Source"),items(message,"Key"),items(message,"Data")));
        }
        return new DetailedPullResult(Xml.text(response,"CurrentTime"),Xml.text(response,"TerminationTime"),List.copyOf(notices));
    }

    private static Map<String,String> items(Element message, String section) {
        var values = new LinkedHashMap<String,String>();
        for (var value : Xml.elements(Xml.first(message,TYPES,section),TYPES,"SimpleItem",64)) {
            String key = value.getAttribute("Name");
            if (!key.isBlank()) values.put(key,value.getAttribute("Value"));
        }
        return Map.copyOf(values);
    }

    public void setSynchronizationPoint(Subscription subscription, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        lifecycle(target(subscription),SERVICE,"SetSynchronizationPoint","",auth);
    }

    public Subscription renew(Subscription subscription, Duration duration, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        URI address = target(subscription);
        var result = lifecycle(address,WSNT,"Renew",field("TerminationTime",validDuration(duration,3600)),auth);
        return subscription(address, result);
    }

    public void unsubscribe(Subscription subscription, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        lifecycle(target(subscription),WSNT,"Unsubscribe","",auth);
    }

    private static Subscription subscription(URI address, Element response) throws OnvifClient.OnvifException {
        try {
            String namespace = EventV1Xml.subscriptionClockNamespace(response);
            String current = EventV1Xml.childText(response, namespace, "CurrentTime");
            String expiry = EventV1Xml.childText(response, namespace, "TerminationTime");
            if (SERVICE.equals(namespace) && (current.isEmpty() || expiry.isEmpty()))
                throw new OnvifClient.OnvifException(200, "Incomplete ONVIF subscription times");
            return new Subscription(address, current, expiry);
        } catch (InputException invalid) {
            throw new OnvifClient.OnvifException(200, "Invalid ONVIF subscription times");
        }
    }

    private Element lifecycle(URI address, String namespace, String operation, String body, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        var response = invoke(address, namespace, operation, body, auth);
        try {
            EventV1Xml.requireResponse(response, namespace, operation + "Response");
            return response;
        } catch (InputException invalid) {
            throw new OnvifClient.OnvifException(200, "Invalid ONVIF response for " + operation);
        }
    }

    private URI target(Subscription subscription) throws IOException {
        return OnvifClient.vettedMediaEndpoint(endpoint,subscription.endpoint.toASCIIString());
    }

    private Element invoke(URI address, String namespace, String operation, String body, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        String action = switch (operation) {
            case "CreatePullPointSubscription", "GetEventProperties" -> SERVICE + "/EventPortType/" + operation + "Request";
            case "PullMessages" -> SERVICE + "/PullPointSubscription/PullMessagesRequest";
            case "SetSynchronizationPoint" -> SERVICE + "/PullPointSubscription/SetSynchronizationPointRequest";
            default -> "http://docs.oasis-open.org/wsn/bw-2/SubscriptionManager/" + operation + "Request";
        };
        String head = "<wsa:To xmlns:wsa=\""+WSA+"\">"+Xml.escape(address.toASCIIString())+"</wsa:To>"
            +"<wsa:Action xmlns:wsa=\""+WSA+"\">"+action+"</wsa:Action>";
        return transport.call(address,namespace,operation,body,head,action,auth);
    }

    private static String validDuration(Duration duration, int maximumSeconds) {
        if (duration == null || duration.isNegative() || duration.isZero() || duration.compareTo(Duration.ofSeconds(maximumSeconds))>0) {
            throw new IllegalArgumentException("Subscription duration exceeds the SDK bounds");
        }
        return duration.toString();
    }

    private static String field(String name, String content) {
        return "<m:"+name+">"+Xml.escape(content)+"</m:"+name+">";
    }
}
