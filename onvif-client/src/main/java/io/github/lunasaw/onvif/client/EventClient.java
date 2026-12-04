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

    public EventClient(OnvifClient transport, URI endpoint) {
        this.transport = Objects.requireNonNull(transport);
        this.endpoint = Objects.requireNonNull(endpoint);
    }

    public Subscription subscribe(Duration duration, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        var response = invoke(endpoint,SERVICE,"CreatePullPointSubscription",
            field("InitialTerminationTime",validDuration(duration,3600)),auth);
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
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Message limit must be between 1 and 100");
        var response = invoke(target(subscription),SERVICE,"PullMessages",
            field("Timeout",validDuration(wait,20))+field("MessageLimit",Integer.toString(limit)),auth);
        var notices = new ArrayList<Notification>();
        for (var item : Xml.elements(response,WSNT,"NotificationMessage",limit)) {
            var message = Xml.first(item,TYPES,"Message");
            var values = new LinkedHashMap<String,String>();
            var data = Xml.first(message,TYPES,"Data");
            for (var value : Xml.elements(data,TYPES,"SimpleItem",64)) {
                String key = value.getAttribute("Name");
                if (!key.isBlank()) values.put(key,value.getAttribute("Value"));
            }
            notices.add(new Notification(Xml.text(item,"Topic"),message == null ? "" : message.getAttribute("UtcTime"),Map.copyOf(values)));
        }
        return new PullResult(Xml.text(response,"CurrentTime"),Xml.text(response,"TerminationTime"),List.copyOf(notices));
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
