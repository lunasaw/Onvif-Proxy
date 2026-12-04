package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Bounded, pull-only subscription support for deterministic synthetic motion. */
final class OnvifEvents implements AutoCloseable {
    static final String PATH = "/onvif/events_service";
    private static final String SUBSCRIPTIONS = PATH + "/subscription/";
    private static final String TOPIC_EXPRESSION = "tns1:RuleEngine/CellMotionDetector/Motion";
    private static final String CONCRETE = "http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet";
    private static final int MAX_SUBSCRIPTIONS = 24;
    private static final int MAX_MESSAGES = 16;
    private static final int MAX_WAIT = 30;
    private static final long MAX_LIFETIME = 300;
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final Semaphore pullSlots = new Semaphore(4);
    private final String base;
    private boolean closed;

    OnvifEvents(String base) { this.base = base; }

    static boolean acceptsPath(String path) {
        return PATH.equals(path) || path.startsWith(SUBSCRIPTIONS)
            && path.substring(SUBSCRIPTIONS.length()).matches("[0-9a-f-]{36}");
    }

    Reply dispatch(String path, Element command) {
        try {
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
            Subscription subscription = subscriptions.get(id);
            if (!active(id, subscription)) return fault(404, "PullPoint subscription does not exist or expired");
            if (tag(command, EVENTS, "PullMessages")) return pull(command, id, subscription);
            if (tag(command, WSN, "Renew")) return renew(command, id, subscription);
            if (tag(command, WSN, "Unsubscribe")) return unsubscribe(id, subscription);
            if (tag(command, EVENTS, "SetSynchronizationPoint")) return synchronize(id, subscription);
            return fault(400, "Operation not supported by this PullPoint");
        } catch (IllegalArgumentException ex) {
            return fault(400, ex.getMessage());
        }
    }

    private synchronized Reply create(Element command) {
        if (closed) return fault(503, "Events service stopped");
        if (child(command, EVENTS, "SubscriptionPolicy") != null) throw new IllegalArgumentException("Subscription policies are not supported");
        var filter = child(command, EVENTS, "Filter");
        if (filter != null) {
            var expression = child(filter, WSN, "TopicExpression");
            if (expression == null || child(filter, WSN, "MessageContent") != null
                || !filter.getTextContent().strip().equals(expression.getTextContent().strip())
                || !expression.getTextContent().strip().matches("(?:[A-Za-z_][\\w.-]*:)?RuleEngine/CellMotionDetector/Motion")) {
                throw new IllegalArgumentException("Only the lab motion topic filter is supported");
            }
        }
        subscriptions.forEach(this::active);
        if (subscriptions.size() >= MAX_SUBSCRIPTIONS) return fault(429, "PullPoint subscription limit reached");
        Instant now = Instant.now();
        Instant end = lifetime(value(command, EVENTS, "InitialTerminationTime"), now);
        String id = UUID.randomUUID().toString();
        Subscription subscription = new Subscription(end);
        subscription.queue.add(new Motion(true, now, "Changed"));
        subscription.queue.add(new Motion(false, now, "Changed"));
        subscriptions.put(id, subscription);
        return success("<tev:CreatePullPointSubscriptionResponse><tev:SubscriptionReference>"
            + element("wsa:Address", base + SUBSCRIPTIONS + id) + "</tev:SubscriptionReference>"
            + times("wsnt", now, end) + "</tev:CreatePullPointSubscriptionResponse>");
    }

    private Reply pull(Element command, String id, Subscription subscription) {
        String rawTimeout = value(command, EVENTS, "Timeout").strip();
        Duration timeout = duration(rawTimeout, Duration.ofSeconds(1), MAX_WAIT, "PullMessages timeout");
        int max = limit(value(command, EVENTS, "MessageLimit"));
        if (!pullSlots.tryAcquire()) return fault(429, "Too many concurrent PullMessages requests");
        try {
            long start = System.nanoTime();
            long maxNanos = timeout.toNanos();
            synchronized (subscription) {
                while (subscription.queue.isEmpty() && active(id, subscription)) {
                    long budget = maxNanos - (System.nanoTime() - start);
                    long expiry = Duration.between(Instant.now(), subscription.expires).toNanos();
                    if (Math.min(budget, expiry) <= 0) break;
                    try {
                        TimeUnit.NANOSECONDS.timedWait(subscription, Math.min(budget, expiry));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return fault(503, "PullMessages interrupted");
                    }
                }
                if (!active(id, subscription)) return fault(404, "PullPoint subscription does not exist or expired");
                StringBuilder response = new StringBuilder("<tev:PullMessagesResponse>")
                    .append(times("tev", Instant.now(), subscription.expires));
                for (int i = 0; i < max && !subscription.queue.isEmpty(); i++) {
                    response.append(notification(subscription.queue.removeFirst()));
                }
                return success(response.append("</tev:PullMessagesResponse>").toString());
            }
        } finally {
            pullSlots.release();
        }
    }

    private Reply renew(Element command, String id, Subscription subscription) {
        synchronized (subscription) {
            if (!active(id, subscription)) return fault(404, "PullPoint subscription does not exist or expired");
            Instant now = Instant.now();
            subscription.expires = lifetime(value(command, WSN, "TerminationTime"), now);
            subscription.notifyAll();
            return success("<wsnt:RenewResponse>" + times("wsnt", now, subscription.expires) + "</wsnt:RenewResponse>");
        }
    }

    private Reply unsubscribe(String id, Subscription subscription) {
        synchronized (subscription) {
            if (!active(id, subscription)) return fault(404, "PullPoint subscription does not exist or expired");
            subscriptions.remove(id, subscription);
            subscription.notifyAll();
            return success("<wsnt:UnsubscribeResponse/>");
        }
    }

    private Reply synchronize(String id, Subscription subscription) {
        synchronized (subscription) {
            if (!active(id, subscription)) return fault(404, "PullPoint subscription does not exist or expired");
            subscription.queue.clear();
            subscription.queue.add(new Motion(false, Instant.now(), "Initialized"));
            subscription.notifyAll();
            return success("<tev:SetSynchronizationPointResponse/>");
        }
    }

    private boolean active(String key, Subscription subscription) {
        if (subscription == null || subscriptions.get(key) != subscription) return false;
        if (subscription.expires.isAfter(Instant.now())) return true;
        subscriptions.remove(key, subscription);
        return false;
    }

    private static Instant lifetime(String raw, Instant now) {
        try {
            String value = raw.strip();
            if (value.isEmpty()) return now.plusSeconds(60);
            if (value.startsWith("P")) {
                Duration lifetime = duration(value, null, MAX_LIFETIME, "PullPoint lifetime");
                if (lifetime.isZero()) throw new IllegalArgumentException("PullPoint lifetime must be positive");
                return now.plus(lifetime);
            }
            Instant absolute = Instant.parse(value);
            if (absolute.isAfter(now) && !absolute.isAfter(now.plusSeconds(MAX_LIFETIME))) return absolute;
        } catch (DateTimeParseException | ArithmeticException ignored) {
            // Normalize invalid times without disclosing client-supplied content.
        }
        throw new IllegalArgumentException("PullPoint lifetime must be in the next 300 seconds");
    }

    private static Duration duration(String value, Duration fallback, long maxSeconds, String label) {
        try {
            Duration duration = value.isEmpty() ? fallback : Duration.parse(value);
            if (duration != null && !duration.isNegative() && duration.compareTo(Duration.ofSeconds(maxSeconds)) <= 0) return duration;
        } catch (DateTimeParseException | ArithmeticException ignored) {
            // Normalize invalid times without disclosing client-supplied content.
        }
        throw new IllegalArgumentException(label + " must be between PT0S and PT" + maxSeconds + "S");
    }

    private static int limit(String raw) {
        try {
            int n = Integer.parseInt(raw.strip());
            if (n > 0 && n <= MAX_MESSAGES) return n;
        } catch (NumberFormatException ignored) {
            // Report the allowed range below.
        }
        throw new IllegalArgumentException("PullMessages MessageLimit must be between 1 and " + MAX_MESSAGES);
    }

    private static String times(String prefix, Instant now, Instant expiry) {
        return element(prefix + ":CurrentTime", now.toString()) + element(prefix + ":TerminationTime", expiry.toString());
    }

    private static String notification(Motion motion) {
        return "<wsnt:NotificationMessage><wsnt:Topic Dialect=\"" + CONCRETE + "\">" + TOPIC_EXPRESSION
            + "</wsnt:Topic><wsnt:Message><tt:Message UtcTime=\"" + motion.time + "\" PropertyOperation=\""
            + motion.operation + "\"><tt:Source><tt:SimpleItem Name=\"VideoSourceConfigurationToken\" Value=\"video-main\"/>"
            + "</tt:Source><tt:Data><tt:SimpleItem Name=\"IsMotion\" Value=\"" + motion.active
            + "\"/></tt:Data></tt:Message></wsnt:Message></wsnt:NotificationMessage>";
    }

    private static Reply properties() {
        return success("<tev:GetEventPropertiesResponse xmlns:wstop=\"http://docs.oasis-open.org/wsn/t-1\" "
            + "xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><tev:TopicNamespaceLocation>http://www.onvif.org/ver10/topics/topicns.xml"
            + "</tev:TopicNamespaceLocation><wsnt:FixedTopicSet>true</wsnt:FixedTopicSet><wstop:TopicSet>"
            + "<tns1:RuleEngine><CellMotionDetector><Motion wstop:topic=\"true\"><tt:MessageDescription IsProperty=\"true\">"
            + "<tt:Source><tt:SimpleItemDescription Name=\"VideoSourceConfigurationToken\" Type=\"tt:ReferenceToken\"/></tt:Source>"
            + "<tt:Data><tt:SimpleItemDescription Name=\"IsMotion\" Type=\"xs:boolean\"/></tt:Data></tt:MessageDescription>"
            + "</Motion></CellMotionDetector></tns1:RuleEngine></wstop:TopicSet>"
            + element("tev:TopicExpressionDialect", CONCRETE)
            + "<tev:MessageContentSchemaLocation>http://www.onvif.org/ver10/schema/onvif.xsd</tev:MessageContentSchemaLocation>"
            + "</tev:GetEventPropertiesResponse>");
    }

    @Override public synchronized void close() {
        closed = true;
        var values = new java.util.ArrayList<>(subscriptions.values());
        subscriptions.clear();
        for (var entry : values) synchronized (entry) { entry.notifyAll(); }
    }

    private record Motion(boolean active, Instant time, String operation) {}
    private static final class Subscription {
        private volatile Instant expires;
        private final ArrayDeque<Motion> queue = new ArrayDeque<>();
        private Subscription(Instant expires) { this.expires = expires; }
    }
}
