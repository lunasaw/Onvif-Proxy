package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.w3c.dom.Element;

/** ONVIF PullPoint lifecycle; no background polling or automatic retry is added to a caller's request. */
public final class EventClient {
    public static final String SERVICE = "http://www.onvif.org/ver10/events/wsdl";
    private static final String WSNT = "http://docs.oasis-open.org/wsn/b-2";
    private static final String WSA = "http://www.w3.org/2005/08/addressing";
    private static final String TYPES = "http://www.onvif.org/ver10/schema";
    private final OnvifClient transport;
    private final URI endpoint;

    public record Subscription(URI endpoint, String currentTime, String terminationTime) {}
    public record Notification(String topic, String utc, Map<String,String> data) {}
    public record PullResult(String currentTime, String terminationTime, List<Notification> notifications) {}
    /** Keep Source and Key separate from Data, even if they use the same item name. */
    public record DetailedNotification(String topic, String utc, String propertyOperation,
                                       Map<String,String> source, Map<String,String> key, Map<String,String> data) {}
    public record DetailedPullResult(String currentTime, String terminationTime, List<DetailedNotification> notifications) {}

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
        var response = invoke(endpoint,SERVICE,"CreatePullPointSubscription",
            selection + field("InitialTerminationTime",validDuration(duration,3600)),auth);
        Element ref = Xml.first(response,SERVICE,"SubscriptionReference");
        if (Xml.first(ref,WSA,"ReferenceParameters") != null) {
            throw new OnvifClient.OnvifException(200,"This release does not support WS-Addressing reference parameters");
        }
        String address = Xml.text(ref,"Address");
        URI uri = OnvifClient.vettedMediaEndpoint(endpoint,address);
        return new Subscription(uri,Xml.text(response,"CurrentTime"),Xml.text(response,"TerminationTime"));
    }

    public PullResult pull(Subscription subscription, Duration wait, int limit, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        DetailedPullResult result = pullDetailed(subscription,wait,limit,auth);
        return new PullResult(result.currentTime(), result.terminationTime(), result.notifications().stream()
            .map(n -> new Notification(n.topic(), n.utc(), n.data())).toList());
    }

    public DetailedPullResult pullDetailed(Subscription subscription, Duration wait, int limit, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Message limit must be between 1 and 100");
        var response = invoke(target(subscription),SERVICE,"PullMessages",
            field("Timeout",validDuration(wait,20))+field("MessageLimit",Integer.toString(limit)),auth);
        return decodePullMessages(response,limit);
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
        invoke(target(subscription),SERVICE,"SetSynchronizationPoint","",auth);
    }

    public Subscription renew(Subscription subscription, Duration duration, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        URI address = target(subscription);
        var result = invoke(address,WSNT,"Renew",field("TerminationTime",validDuration(duration,3600)),auth);
        return new Subscription(address,Xml.text(result,"CurrentTime"),Xml.text(result,"TerminationTime"));
    }

    public void unsubscribe(Subscription subscription, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        invoke(target(subscription),WSNT,"Unsubscribe","",auth);
    }

    private URI target(Subscription subscription) throws IOException {
        return OnvifClient.vettedMediaEndpoint(endpoint,subscription.endpoint.toASCIIString());
    }

    private Element invoke(URI address, String namespace, String operation, String body, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        String action = switch (operation) {
            case "CreatePullPointSubscription" -> SERVICE + "/EventPortType/CreatePullPointSubscriptionRequest";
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
