package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** One device's PullPoints. No device or network calls while holding the queue lock. */
final class OnvifEvents implements AutoCloseable {
    static final String PATH = "/onvif/events_service";
    private static final String SUBSCRIPTIONS = PATH + "/subscription/";
    private static final int MAX_SUBSCRIPTIONS = 24, MAX_MESSAGES = 16, MAX_WAIT = 30, MAX_LIFETIME = 300;
    private final Map<String, Subscription> subscriptions = new HashMap<>();
    private final String base;
    private final boolean fixture;
    private final Runnable detach;
    private final Set<EventSource.Topic> topics;
    private Map<Key, EventSource.State> current = Map.of();
    private int capacity = 64;
    private boolean closed;
    private long sequence, dropped;
    private int pulling;

    OnvifEvents(String base) { this(base, null); }

    OnvifEvents(String base, EventSource source) {
        this.base = base;
        fixture = source == null;
        topics = fixture ? Set.of(EventSource.Topic.MOTION) : EnumSet.allOf(EventSource.Topic.class);
        detach = fixture ? () -> {} : source.attach(this::refresh);
    }

    private record Key(String source, EventSource.Topic topic) {}
    private record Message(EventSource.State state, String operation, long sequence) {}

    private static final class Subscription {
        final EventFilter filter;
        final ArrayDeque<Message> queue = new ArrayDeque<>();
        long deadline, firstDropped;
        Instant expires;
        boolean pulling;

        Subscription(EventFilter filter, Instant now, Instant expires) {
            this.filter = filter;
            renew(now, expires);
        }

        void renew(Instant now, Instant expiry) {
            deadline = System.nanoTime() + Duration.between(now, expiry).toNanos();
            expires = expiry;
        }
    }

    private synchronized void refresh(List<EventSource.State> values) {
        if (closed) return;
        if (values.size() > 512) throw new IllegalArgumentException("Too many event properties");
        var next = new LinkedHashMap<Key, EventSource.State>();
        for (var value : values) {
            if (next.put(new Key(value.source(), value.topic()), value) != null)
                throw new IllegalArgumentException("Duplicate event property");
        }
        expire();
        // A channel expansion may itself add more than 64 properties at once.
        // Never shrink the bound below an already retained snapshot.
        capacity = Math.max(capacity, next.size());
        current.forEach((key, old) -> {
            if (!next.containsKey(key)) broadcast(old, "Deleted");
        });
        next.forEach((key, value) -> {
            var old = current.get(key);
            if (old == null) broadcast(value, "Initialized");
            else if (old.active() != value.active()) broadcast(value, "Changed");
        });
        current = next;
        notifyAll();
    }

    private void broadcast(EventSource.State state, String operation) {
        Message update = new Message(state, operation, ++sequence);
        for (var sub : subscriptions.values()) {
            if (!sub.filter.accepts(state)) continue;
            // Always retain the newest values and surface a discontinuity before consuming them.
            if (sub.queue.size() >= capacity) {
                long lost = sub.queue.removeFirst().sequence();
                if (sub.firstDropped == 0) sub.firstDropped = lost;
                dropped++;
            }
            sub.queue.addLast(update);
        }
    }

    static boolean acceptsPath(String path) {
        return PATH.equals(path) || path.startsWith(SUBSCRIPTIONS)
            && path.substring(SUBSCRIPTIONS.length()).matches("[0-9a-f-]{36}");
    }

    synchronized int subscriptionCount() { expire(); return subscriptions.size(); }
    synchronized long droppedCount() { return dropped; }

    private void expire() {
        long now = System.nanoTime();
        if (subscriptions.values().removeIf(s -> now - s.deadline >= 0)) notifyAll();
    }

    synchronized Reply dispatch(String path, Element command) {
        try {
            if (closed) return fault(503, "Events service stopped");
            expire();
            if (PATH.equals(path)) {
                if (tag(command, EVENTS, "GetServiceCapabilities")) {
                    return success("<tev:GetServiceCapabilitiesResponse><tev:Capabilities "
                        + "WSSubscriptionPolicySupport=\"false\" WSPullPointSupport=\"true\" WSPausableSubscriptionManagerInterfaceSupport=\"false\" "
                        + "MaxPullPoints=\"" + MAX_SUBSCRIPTIONS + "\" PersistentNotificationStorage=\"false\"/>"
                        + "</tev:GetServiceCapabilitiesResponse>");
                }
                if (tag(command, EVENTS, "GetEventProperties")) return properties();
                if (tag(command, EVENTS, "CreatePullPointSubscription")) return create(command);
                return fault(400, "Operation not supported by this events service");
            }
            String id = path.substring(SUBSCRIPTIONS.length());
            var sub = subscriptions.get(id);
            if (sub == null) return fault(404, "PullPoint does not exist or expired");
            if (tag(command, EVENTS, "PullMessages")) return pull(command, id, sub);
            if (tag(command, WSN, "Renew")) {
                Instant now = Instant.now();
                sub.renew(now, lifetime(value(command, WSN, "TerminationTime"), now));
                notifyAll();
                return success("<wsnt:RenewResponse>" + times("wsnt", now, sub.expires) + "</wsnt:RenewResponse>");
            }
            if (tag(command, WSN, "Unsubscribe")) {
                subscriptions.remove(id);
                notifyAll();
                return success("<wsnt:UnsubscribeResponse/>");
            }
            if (tag(command, EVENTS, "SetSynchronizationPoint")) {
                initialize(sub, false);
                notifyAll();
                return success("<tev:SetSynchronizationPointResponse/>");
            }
            return fault(400, "Operation not supported by this PullPoint");
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return fault(400, "Invalid event filter, timeout or message limit");
        }
    }

    private void initialize(Subscription sub, boolean initial) {
        sub.queue.clear();
        sub.firstDropped = 0;
        Instant now = Instant.now();
        if (fixture) {
            if (initial) sub.queue.add(new Message(new EventSource.State("video-main", EventSource.Topic.MOTION, true, now, ""), "Changed", ++sequence));
            sub.queue.add(new Message(new EventSource.State("video-main", EventSource.Topic.MOTION, false, now, ""),
                initial ? "Changed" : "Initialized", ++sequence));
        } else {
            for (var state : current.values()) {
                if (sub.filter.accepts(state)) sub.queue.add(new Message(
                    new EventSource.State(state.source(), state.topic(), state.active(), now, state.eventId()), "Initialized", ++sequence));
            }
        }
    }

    private Reply create(Element command) {
        Element selection = null, lifetime = null;
        for (var node = command.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element field)) continue;
            if (selection == null && tag(field, EVENTS, "Filter")) selection = field;
            else if (lifetime == null && tag(field, EVENTS, "InitialTerminationTime")) lifetime = field;
            else return fault(400, "Unsupported subscription option");
        }
        var filter = EventFilter.read(selection, topics);
        if (filter.source() != null && !(fixture ? "video-main".equals(filter.source())
                : current.values().stream().anyMatch(filter::accepts))) return fault(400, "Unknown event source");
        if (subscriptions.size() >= MAX_SUBSCRIPTIONS) return fault(429, "PullPoint subscription limit reached");
        Instant now = Instant.now();
        var sub = new Subscription(filter, now, lifetime(value(command, EVENTS, "InitialTerminationTime"), now));
        initialize(sub, true);
        String id = UUID.randomUUID().toString();
        subscriptions.put(id, sub);
        return success("<tev:CreatePullPointSubscriptionResponse><tev:SubscriptionReference>"
            + element("wsa:Address", base + SUBSCRIPTIONS + id) + "</tev:SubscriptionReference>"
            + times("wsnt", now, sub.expires) + "</tev:CreatePullPointSubscriptionResponse>");
    }

    private Reply pull(Element command, String id, Subscription sub) {
        String raw = value(command, EVENTS, "Timeout").strip();
        Duration timeout;
        try { timeout = raw.isEmpty() ? Duration.ofSeconds(1) : Duration.parse(raw); }
        catch (DateTimeParseException invalid) { return fault(400, "Invalid timeout"); }
        if (timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(MAX_WAIT)) > 0) return fault(400, "Invalid timeout");
        int max = Math.min(MAX_MESSAGES, Integer.parseInt(value(command, EVENTS, "MessageLimit").strip()));
        if (max < 1) return fault(400, "MessageLimit must be positive");
        if (sub.pulling) return fault(409, "Another PullMessages is pending");
        if (pulling >= 4) return fault(429, "Too many concurrent PullMessages requests");
        pulling++;
        sub.pulling = true;
        try {
            long end = System.nanoTime() + timeout.toNanos();
            while (sub.queue.isEmpty() && subscriptions.get(id) == sub) {
                long now = System.nanoTime();
                long remaining = Math.min(end - now, sub.deadline - now);
                if (remaining <= 0) break;
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return fault(503, "PullMessages interrupted");
                }
            }
            expire();
            if (subscriptions.get(id) != sub) return fault(404, "PullPoint does not exist or expired");
            if (sub.firstDropped != 0) {
                long missing = sub.firstDropped;
                sub.firstDropped = 0;
                return fault(409, "Queue overflow at " + missing + ", request SetSynchronizationPoint");
            }
            StringBuilder response = new StringBuilder("<tev:PullMessagesResponse>")
                .append(times("tev", Instant.now(), sub.expires));
            for (int i = 0; i < max && !sub.queue.isEmpty(); i++) response.append(notification(sub.queue.removeFirst()));
            return success(response.append("</tev:PullMessagesResponse>").toString());
        } finally {
            sub.pulling = false;
            pulling--;
        }
    }

    private static Instant lifetime(String raw, Instant now) {
        try {
            String value = raw.strip();
            if (value.isEmpty()) return now.plusSeconds(60);
            Instant expiry = value.startsWith("P") ? now.plus(Duration.parse(value)) : Instant.parse(value);
            if (expiry.isAfter(now) && !expiry.isAfter(now.plusSeconds(MAX_LIFETIME))) return expiry;
        } catch (java.time.DateTimeException | ArithmeticException ignored) {
            // A SOAP fault must not quote untrusted request content.
        }
        throw new IllegalArgumentException("Out of range lifetime");
    }

    private static String times(String prefix, Instant now, Instant expiry) {
        return element(prefix + ":CurrentTime", now.toString()) + element(prefix + ":TerminationTime", expiry.toString());
    }

    private static String item(String name, String value) {
        return "<tt:SimpleItem Name=\"" + name + "\" Value=\"" + esc(value) + "\"/>";
    }

    private String notification(Message message) {
        EventSource.State s = message.state();
        String metadata = fixture ? "" : item("Sequence", Long.toString(message.sequence())) + item("EventId", s.eventId());
        return "<wsnt:NotificationMessage><wsnt:Topic Dialect=\"" + EventFilter.CONCRETE + "\">tns1:" + s.topic().path
            + "</wsnt:Topic><wsnt:Message><tt:Message UtcTime=\"" + s.time() + "\" PropertyOperation=\""
            + message.operation() + "\"><tt:Source>" + item("VideoSourceConfigurationToken", s.source()) + "</tt:Source>"
            + "<tt:Data>" + item(s.topic().field, Boolean.toString(s.active())) + metadata
            + "</tt:Data></tt:Message></wsnt:Message></wsnt:NotificationMessage>";
    }

    private String topic(EventSource.Topic topic, String tag) {
        String metadata = fixture ? "" : "<tt:SimpleItemDescription Name=\"Sequence\" Type=\"xs:long\"/>"
            + "<tt:SimpleItemDescription Name=\"EventId\" Type=\"xs:string\"/>";
        return "<" + tag + " wstop:topic=\"true\"><tt:MessageDescription IsProperty=\"true\">"
            + "<tt:Source><tt:SimpleItemDescription Name=\"VideoSourceConfigurationToken\" Type=\"tt:ReferenceToken\"/></tt:Source>"
            + "<tt:Data><tt:SimpleItemDescription Name=\"" + topic.field + "\" Type=\"xs:boolean\"/>" + metadata
            + "</tt:Data></tt:MessageDescription></" + tag + ">";
    }

    private Reply properties() {
        String extra = fixture ? "" : "<tns1:VideoSource>" + topic(EventSource.Topic.TAMPER, "Tamper")
            + topic(EventSource.Topic.VIDEO_LOSS, "SignalLoss") + "</tns1:VideoSource><tns1:Device><Hardware>"
            + topic(EventSource.Topic.STORAGE, "StorageFailure") + "</Hardware></tns1:Device>";
        return success("<tev:GetEventPropertiesResponse xmlns:wstop=\"http://docs.oasis-open.org/wsn/t-1\" "
            + "xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><tev:TopicNamespaceLocation>http://www.onvif.org/ver10/topics/topicns.xml"
            + "</tev:TopicNamespaceLocation><wsnt:FixedTopicSet>true</wsnt:FixedTopicSet><wstop:TopicSet>"
            + "<tns1:RuleEngine><CellMotionDetector>" + topic(EventSource.Topic.MOTION, "Motion")
            + "</CellMotionDetector></tns1:RuleEngine>" + extra + "</wstop:TopicSet>"
            + element("tev:TopicExpressionDialect", EventFilter.CONCRETE)
            + element("tev:MessageContentFilterDialect", EventFilter.ITEM)
            + element("tev:MessageContentSchemaLocation", "http://www.onvif.org/ver10/schema/onvif.xsd")
            + "</tev:GetEventPropertiesResponse>");
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            subscriptions.clear();
            current = Map.of();
            notifyAll();
        }
        detach.run();
    }
}
