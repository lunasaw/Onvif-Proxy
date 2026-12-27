package io.github.lunasaw.onvif.client;

import static io.github.lunasaw.onvif.client.EventFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lunasaw.onvif.client.EventClient.Subscription;
import io.github.lunasaw.onvif.client.OnvifClient.OnvifException;
import io.github.lunasaw.onvif.client.OnvifClient.SoapReply;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

class EventClientLifecycleTest {
    private static final URI SERVICE_URI = URI.create("https://camera.invalid/events");
    private static final URI SUB_URI = URI.create("https://camera.invalid/events/subscriptions/v1");
    private static final Duration TTL = Duration.ofMinutes(1);
    private static final Duration WAIT = Duration.ofSeconds(3);
    private static final Subscription SUB = new Subscription(SUB_URI, "", "");

    /** Only the wire peer is substituted. Requests, WS-Addressing and response XML go through the client. */
    private static final class Peer implements OnvifClient.SoapExchange {
        final ArrayDeque<CompletableFuture<SoapReply>> pending = new ArrayDeque<>();
        final List<Element> requests = new ArrayList<>();
        final CountDownLatch submitted = new CountDownLatch(1);

        EventClient client(Duration deadline) {
            return new EventClient(new OnvifClient(deadline, false, this), SERVICE_URI);
        }

        void reply(String fixture) throws IOException {
            reply(200, bytes(fixture));
        }

        void reply(int status, byte[] body) {
            pending.add(CompletableFuture.completedFuture(new SoapReply(status, body, "")));
        }

        @Override public CompletableFuture<SoapReply> submit(URI uri, String action, String envelope, String authorization) {
            try {
                Element request = Xml.parse(envelope.getBytes(StandardCharsets.UTF_8));
                assertEquals(uri.toString(), first(request, WSA, "To").getTextContent());
                assertEquals(action, first(request, WSA, "Action").getTextContent());
                assertNull(authorization);
                requests.add(request);
                submitted.countDown();
                return pending.removeFirst();
            } catch (IOException badEnvelope) {
                throw new AssertionError(badEnvelope);
            }
        }

        void verify(String... names) throws IOException {
            assertEquals(names.length, requests.size());
            assertTrue(pending.isEmpty());
            for (int i = 0; i < names.length; i++) {
                var actual = requests.get(i);
                var expected = envelope(names[i] + "-request");
                assertEquals(first(expected, WSA, "To").getTextContent(), first(actual, WSA, "To").getTextContent());
                assertEquals(first(expected, WSA, "Action").getTextContent(), first(actual, WSA, "Action").getTextContent());
                assertEquals(shape(first(expected, SOAP, "Body")), shape(first(actual, SOAP, "Body")));
            }
        }

        private static List<String> shape(Element element) {
            var result = new ArrayList<String>();
            result.add("{" + element.getNamespaceURI() + "}" + element.getLocalName());
            for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element e) result.addAll(shape(e));
                else if (!child.getTextContent().isBlank()) result.add(child.getTextContent());
            }
            result.add("/");
            return result;
        }
    }

    @Test void usesAdvertisedEndpointThenPullPointWithFrozenActionsAndTimes() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(8));
        for (String name : List.of("properties", "subscribe", "pull", "pull-empty", "sync", "renew", "unsubscribe"))
            peer.reply(name);
        var properties = client.getEventProperties(null);
        assertTrue(properties.supports(TOPICS, VIDEO));
        assertTrue(properties.supports(TOPICS, RULE));
        var original = client.subscribe(TTL, null);
        assertEquals(new Subscription(SUB_URI, "2026-12-26T00:00:00Z", "2026-12-26T00:01:00Z"), original);
        var pull = client.pullLosslessV1(original, WAIT, 10, null);
        assertEquals(2, pull.notifications().size());
        assertEquals("2026-12-26T00:00:02Z", pull.currentTime());
        assertEquals(original.terminationTime(), pull.terminationTime());
        var empty = client.pullLosslessV1(original, WAIT, 10, null);
        assertEquals(List.of(), empty.notifications());
        assertEquals(List.of(), empty.rejections());
        assertEquals("2026-12-26T00:00:06Z", empty.currentTime());
        assertEquals(original.terminationTime(), empty.terminationTime());
        client.setSynchronizationPoint(original, null);
        var renewed = client.renew(original, TTL.multipliedBy(2), null);
        assertEquals(new Subscription(SUB_URI, "2026-12-26T00:00:07Z", "2026-12-26T00:02:07Z"), renewed);
        assertEquals("2026-12-26T00:01:00Z", original.terminationTime());
        client.unsubscribe(renewed, null);
        peer.verify("properties", "subscribe", "pull", "pull", "sync", "renew", "unsubscribe");
    }

    @Test void faultAndExpiredSubscriptionAreExplicitAndDoNotLeakWireText() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(1));
        for (int status : List.of(200, 400, 500, 401, 403, 404, 409)) {
            peer.reply(status, bytes("fault"));
            var exception = assertThrows(OnvifException.class, () -> client.pullLosslessV1(SUB, WAIT, 10, null));
            assertEquals(status, exception.status());
            assertFalse(exception.getMessage().contains("Expired subscription fixture"));
            assertFalse(exception.getMessage().contains("camera.invalid"));
        }
        peer.reply(500, bytes("fault"));
        assertThrows(OnvifException.class, () -> client.renew(SUB, TTL, null));
        peer.reply(404, bytes("fault"));
        assertThrows(OnvifException.class, () -> client.unsubscribe(SUB, null));
        peer.reply("fault");
        assertThrows(OnvifException.class, () -> client.getEventProperties(null));
        assertEquals(10, peer.requests.size());
        assertTrue(peer.pending.isEmpty());
    }

    @Test void timeoutCancelsPendingPullAndLeavesReleaseToTheOwner() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofMillis(30));
        var stalled = new CompletableFuture<SoapReply>();
        peer.pending.add(stalled);
        peer.reply("unsubscribe");
        assertThrows(HttpTimeoutException.class, () -> client.pullLosslessV1(SUB, WAIT, 10, null));
        assertTrue(stalled.isCancelled());
        assertEquals(1, peer.requests.size());
        client.unsubscribe(SUB, null);
        peer.verify("pull", "unsubscribe");
    }

    @Test void interruptionCancelsOutstandingWorkAndCannotConsumeALateResult() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(8));
        var stalled = new CompletableFuture<SoapReply>();
        peer.pending.add(stalled);
        var task = new FutureTask<>(() -> client.pullLosslessV1(SUB, WAIT, 10, null));
        var worker = new Thread(task, "in-memory-onvif-pull");
        worker.start();
        try {
            assertTrue(peer.submitted.await(2, TimeUnit.SECONDS));
            worker.interrupt();
            var ex = assertThrows(ExecutionException.class, () -> task.get(2, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, ex.getCause());
            assertTrue(stalled.isCancelled());
            assertFalse(stalled.complete(new SoapReply(200, bytes("pull"), "")));
            peer.reply("unsubscribe");
            client.unsubscribe(SUB, null);
            peer.verify("pull", "unsubscribe");
        } finally {
            worker.interrupt();
            worker.join(2000);
            assertFalse(worker.isAlive());
        }
    }

    @Test void rejectsInvalidWaitLimitLifetimeAndForeignAddressBeforeSending() {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(8));
        for (var wait : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(20).plusNanos(1)))
            assertThrows(IllegalArgumentException.class, () -> client.pullLosslessV1(SUB, wait, 10, null));
        for (int limit : List.of(0, 101))
            assertThrows(IllegalArgumentException.class, () -> client.pullLosslessV1(SUB, WAIT, limit, null));
        for (var duration : List.of(Duration.ZERO, Duration.ofSeconds(3601))) {
            assertThrows(IllegalArgumentException.class, () -> client.subscribe(duration, null));
            assertThrows(IllegalArgumentException.class, () -> client.renew(SUB, duration, null));
        }
        for (String target : List.of("https://peer.invalid/events", "http://camera.invalid/events")) {
            var foreign = new Subscription(URI.create(target), "", "");
            assertThrows(OnvifException.class, () -> client.pullLosslessV1(foreign, WAIT, 10, null));
            assertThrows(OnvifException.class, () -> client.unsubscribe(foreign, null));
        }
        assertThrows(IllegalArgumentException.class, () -> new OnvifClient(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new OnvifClient(Duration.ofSeconds(31)));
        assertTrue(peer.requests.isEmpty());
    }

    @Test void missingTimesAreNotInventedAndUnsafeSubscriptionReferencesAreRefused() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(1));
        var empty = new String(bytes("pull-empty"), StandardCharsets.UTF_8)
            .replaceAll("<tev:(Current|Termination)Time>[^<]+</tev:(Current|Termination)Time>", "");
        peer.reply(200, empty.getBytes(StandardCharsets.UTF_8));
        var reply = client.pullLosslessV1(SUB, WAIT, 10, null);
        assertEquals("", reply.currentTime());
        assertEquals("", reply.terminationTime());
        var template = new String(bytes("subscribe"), StandardCharsets.UTF_8);
        for (String unsafe : List.of(template.replace("camera.invalid", "peer.invalid"),
            template.replace("https://", "http://"), template.replace("</wsa:Address>", "</wsa:Address><wsa:ReferenceParameters/>"))) {
            peer.reply(200, unsafe.getBytes(StandardCharsets.UTF_8));
            assertThrows(OnvifException.class, () -> client.subscribe(TTL, null));
        }
        peer.verify("pull", "subscribe", "subscribe", "subscribe");
    }

    @Test void requiresOneDirectUnambiguousWsAddressingEndpoint() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        String xml = new String(bytes("subscribe"), StandardCharsets.UTF_8);
        String address = "<wsa:Address>" + SUB_URI + "</wsa:Address>";
        String foreign = "<tev:Address>https://camera.invalid/irrelevant</tev:Address>";
        String ref = "<tev:SubscriptionReference>" + address + "</tev:SubscriptionReference>";
        for (String invalid : List.of(
                xml.replace(address, foreign), xml.replace(address, foreign + address),
                xml.replace(address, address + foreign), xml.replace(address, address + address),
                xml.replace(address, "<tev:Extension>" + address + "</tev:Extension>"),
                xml.replace(address, "<wsa:Address><tev:Other>" + SUB_URI + "</tev:Other></wsa:Address>"),
                xml.replace(ref, ref + ref), xml.replace(ref, "<tev:Extension>" + ref + "</tev:Extension>"),
                xml.replace(ref, ""), xml.replace(address, "<wsa:Address/>"),
                xml.replace("</s:Body>", "<tev:CreatePullPointSubscriptionResponse/></s:Body>"))) {
            assertNotEquals(xml, invalid);
            peer.reply(200, invalid.getBytes(StandardCharsets.UTF_8));
            var failure = assertThrows(OnvifException.class, () -> client.subscribe(TTL, null));
            assertFalse(failure.getMessage().contains("camera.invalid"));
        }
        assertEquals(11, peer.requests.size());
        assertTrue(peer.pending.isEmpty());
    }

    @Test void routesUsingAddressNamespaceAndNotALiteralPrefixOrDescendant() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        String xml = new String(bytes("subscribe"), StandardCharsets.UTF_8)
            .replace("<wsa:Address>", "<wsa:Metadata><wsa:Address>https://camera.invalid/other</wsa:Address>"
                + "</wsa:Metadata><wsa:Address>")
            .replace("wsa:", "route:").replace("xmlns:wsa=", "xmlns:route=");
        peer.reply(200, xml.getBytes(StandardCharsets.UTF_8));
        peer.reply("unsubscribe");
        var subscribed = client.subscribe(TTL, null);
        assertEquals(SUB_URI, subscribed.endpoint());
        client.unsubscribe(subscribed, null);
        peer.verify("subscribe", "unsubscribe");
    }

    @Test void rejectsAmbiguousOrMisdirectedLeaseTimesAndKeepsAbsentFieldsEmpty() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        for (String op : List.of("subscribe", "renew")) {
            String xml = new String(bytes(op), StandardCharsets.UTF_8);
            for (String field : List.of("CurrentTime", "TerminationTime")) {
                String name = "wsnt:" + field;
                for (String invalid : List.of(xml.replace(name, "tev:" + field),
                        xml.replace("<" + name + ">", "<" + name + ">other</" + name + "><" + name + ">"),
                        xml.replace("<" + name + ">", "<" + name + "><tev:Other/>"))) {
                    assertNotEquals(xml, invalid);
                    peer.reply(200, invalid.getBytes(StandardCharsets.UTF_8));
                    if ("subscribe".equals(op)) assertThrows(OnvifException.class, () -> client.subscribe(TTL, null));
                    else assertThrows(OnvifException.class, () -> client.renew(SUB, TTL, null));
                }
            }
            var missing = xml.replaceAll("<wsnt:(Current|Termination)Time>[^<]+</wsnt:(Current|Termination)Time>", "");
            peer.reply(200, missing.getBytes(StandardCharsets.UTF_8));
            assertEquals(SUB, "subscribe".equals(op) ? client.subscribe(TTL, null) : client.renew(SUB, TTL, null));
        }
        assertEquals(14, peer.requests.size());
        assertTrue(peer.pending.isEmpty());
    }

    @Test void lifecycleActionsRejectWrappedOrDuplicateAcknowledgements() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        for (String op : List.of("subscribe", "renew", "sync", "unsubscribe")) {
            String xml = new String(bytes(op), StandardCharsets.UTF_8);
            for (String invalid : List.of(
                    xml.replace("<s:Body>", "<s:Body><tev:Other>").replace("</s:Body>", "</tev:Other></s:Body>"),
                    xml.replace("</s:Body>", "</s:Body><s:Body/>"))) {
                peer.reply(200, invalid.getBytes(StandardCharsets.UTF_8));
                assertThrows(OnvifException.class, () -> {
                    switch (op) {
                        case "subscribe" -> client.subscribe(TTL, null);
                        case "renew" -> client.renew(SUB, TTL, null);
                        case "sync" -> client.setSynchronizationPoint(SUB, null);
                        case "unsubscribe" -> client.unsubscribe(SUB, null);
                        default -> fail(op);
                    }
                });
            }
        }
        assertEquals(8, peer.requests.size());
        assertTrue(peer.pending.isEmpty());
    }

    private static byte[] legacyReply(String name) throws IOException {
        return Files.readAllBytes(Path.of("../docs/contracts/event-client-compat/v1", name + ".xml"));
    }

    @Test void preservesOperatorSubscriptionWithEventsTimesAndWsntExpiryOnlyRenewal() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(5));
        for (String step : List.of("subscribe", "pull", "renew", "unsubscribe")) peer.reply(200, legacyReply(step));
        var point = client.subscribe(Duration.ofMinutes(2), null);
        var address = URI.create("https://camera.invalid/subscription/1");
        assertEquals(new Subscription(address, "2026-12-05T05:00:00Z", "2026-12-05T05:02:00Z"), point);
        var now = Instant.parse(point.currentTime());
        assertEquals(Duration.ofSeconds(120), Duration.between(now, Instant.parse(point.terminationTime())));
        var pull = client.pull(point, Duration.ofSeconds(2), 15, null);
        assertEquals(point.currentTime(), pull.currentTime());
        assertEquals(point.terminationTime(), pull.terminationTime());
        assertEquals(1, pull.notifications().size());
        var row = pull.notifications().get(0);
        assertEquals("Motion", row.topic());
        assertEquals("2026-12-05T05:00:01Z", row.utc());
        assertEquals("true", row.data().get("IsMotion"));
        var renewal = client.renew(point, Duration.ofMinutes(2), null);
        assertEquals(new Subscription(address, "", "2026-12-05T05:03:00Z"), renewal);
        assertEquals(Duration.ofSeconds(180), Duration.between(now, Instant.parse(renewal.terminationTime())));
        client.unsubscribe(renewal, null);
        assertTrue(peer.pending.isEmpty());
        assertEquals(List.of(SERVICE_URI, address, address, address), peer.requests.stream()
            .map(request -> URI.create(first(request, WSA, "To").getTextContent())).toList());
        assertEquals(List.of("CreatePullPointSubscription", "PullMessages", "Renew", "Unsubscribe"),
            peer.requests.stream().map(request -> first(first(request, SOAP, "Body"), "*", "*").getLocalName()).toList());
    }

    @Test void acceptsExactlyOneEventsClockPairRegardlessOfPrefixOrOrder() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        String xml = new String(bytes("subscribe"), StandardCharsets.UTF_8);
        String current = "<wsnt:CurrentTime>2026-12-26T00:00:00Z</wsnt:CurrentTime>";
        String expiry = "<wsnt:TerminationTime>2026-12-26T00:01:00Z</wsnt:TerminationTime>";
        String alternate = xml.replace(current, "").replace(expiry, expiry + current)
            .replace("xmlns:wsnt=\"" + WSNT + "\"", "xmlns:wsnt=\"" + SERVICE + "\"");
        peer.reply(200, alternate.getBytes(StandardCharsets.UTF_8));
        assertEquals(new Subscription(SUB_URI, "2026-12-26T00:00:00Z", "2026-12-26T00:01:00Z"),
            client.subscribe(TTL, null));
        peer.reply(200, xml.replace(current, "").getBytes(StandardCharsets.UTF_8));
        assertEquals(new Subscription(SUB_URI, "", "2026-12-26T00:01:00Z"), client.subscribe(TTL, null));
        peer.reply(200, xml.replace(expiry, "").getBytes(StandardCharsets.UTF_8));
        assertEquals(new Subscription(SUB_URI, "2026-12-26T00:00:00Z", ""), client.subscribe(TTL, null));
        peer.verify("subscribe", "subscribe", "subscribe");
    }

    @Test void deniesIncompleteOrConflictingEventsTimesAndUnsafeLegacyReferences() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        String xml = new String(legacyReply("subscribe"), StandardCharsets.UTF_8);
        String current = "<n:CurrentTime>2026-12-05T05:00:00Z</n:CurrentTime>";
        String expiry = "<n:TerminationTime>2026-12-05T05:02:00Z</n:TerminationTime>";
        for (String invalid : List.of(xml.replace(current, ""), xml.replace(expiry, ""),
                xml.replace(current, "<n:CurrentTime/>"), xml.replace(expiry, "<n:TerminationTime> </n:TerminationTime>"),
                xml.replace(current, current + current), xml.replace(expiry, expiry + expiry),
                xml.replace(expiry, expiry + expiry.replace("n:", "wsnt:")),
                xml.replace(current + expiry, (current + expiry).replace("n:", "tt:")),
                xml.replace(current + expiry, (current + expiry).replace("n:", "")),
                xml.replace(current, "<n:CurrentTime><tt:Other/></n:CurrentTime>"),
                xml.replace("wsa:Address", "n:Address"),
                xml.replace("<wsa:Address>", "<tt:Address>https://camera.invalid/other</tt:Address><wsa:Address>"),
                xml.replace("</wsa:Address>", "</wsa:Address><wsa:ReferenceParameters/>"))) {
            assertNotEquals(xml, invalid);
            peer.reply(200, invalid.getBytes(StandardCharsets.UTF_8));
            var failure = assertThrows(OnvifException.class, () -> client.subscribe(TTL, null));
            assertEquals(200, failure.status());
            assertFalse(failure.toString().contains("camera.invalid"));
        }
        assertEquals(13, peer.requests.size());
        assertTrue(peer.pending.isEmpty());
    }

    @Test void nestedCreateTimesCannotSupplyOrCompeteWithTheLease() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        for (var source : List.of(bytes("subscribe"), legacyReply("subscribe"))) {
            var xml = new String(source, StandardCharsets.UTF_8);
            for (String name : List.of("CurrentTime", "TerminationTime")) {
                String prefix = xml.contains("<wsnt:" + name) ? "wsnt" : "n";
                String field = prefix + ":" + name;
                String start = "<" + field + ">";
                String end = "</" + field + ">";
                String original = xml.substring(xml.indexOf(start), xml.indexOf(end) + end.length());
                String nested = "<wsa:Metadata>" + original + "</wsa:Metadata>";
                for (String invalid : List.of(xml.replace(original, nested), xml.replace(original, nested + original))) {
                    peer.reply(200, invalid.getBytes(StandardCharsets.UTF_8));
                    assertThrows(OnvifException.class, () -> client.subscribe(TTL, null));
                }
            }
        }
        assertEquals(8, peer.requests.size());
        assertTrue(peer.pending.isEmpty());
    }

    @Test void legacyPullAndDetailedPullKeepMapProjectionAndAddressing() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(8));
        peer.reply("pull");
        peer.reply("pull");
        var legacy = client.pull(SUB, WAIT, 10, null);
        var detail = client.pullDetailed(SUB, WAIT, 10, null);
        assertEquals(2, legacy.notifications().size());
        assertEquals("t:" + RULE, legacy.notifications().get(0).topic());
        assertEquals("zone-a", legacy.notifications().get(0).data().get("Zone"));
        assertEquals("Changed", detail.notifications().get(0).propertyOperation());
        assertEquals("east", detail.notifications().get(0).source().get("Rule"));
        assertEquals(legacy.notifications().get(0).data(), detail.notifications().get(0).data());
        peer.verify("pull", "pull");
    }

    @Test void hidesNeitherDuplicateResponsesNorUnexpectedSoapWrappers() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        var text = new String(bytes("pull-empty"), StandardCharsets.UTF_8);
        for (String bad : List.of(
                text.replace("<s:Body>", "<s:Body><tev:Other>").replace("</s:Body>", "</tev:Other></s:Body>"),
                text.replace("</s:Body>", "<tev:PullMessagesResponse/></s:Body>"),
                text.replace("</s:Body>", "</s:Body><s:Body/>"))) {
            peer.reply(200, bad.getBytes(StandardCharsets.UTF_8));
            assertThrows(EventClient.InputException.class, () -> client.pullLosslessV1(SUB, WAIT, 10, null));
        }
        var properties = new String(bytes("properties"), StandardCharsets.UTF_8);
        peer.reply(200, properties.replace("</s:Body>", "<tev:GetEventPropertiesResponse/></s:Body>")
            .getBytes(StandardCharsets.UTF_8));
        assertThrows(EventClient.InputException.class, () -> client.getEventProperties(null));
    }

    @Test void carriesLegacyUsernameTokenWithoutExposingTheSecret() throws Exception {
        var peer = new Peer();
        var client = peer.client(Duration.ofSeconds(2));
        peer.reply("properties");
        var credentials = new OnvifClient.Credentials("fixture", java.util.UUID.randomUUID().toString());
        client.getEventProperties(credentials);
        var request = peer.requests.get(0);
        assertEquals("fixture", first(request, "*", "Username").getTextContent());
        assertFalse(first(request, "*", "Password").getTextContent().isBlank());
        assertFalse(request.getTextContent().contains(credentials.password()));
        peer.verify("properties");
    }

    @Test void transportBodyOverflowCancelsSubscriptionWithoutPartialBytes() {
        var input = new BoundedBody(256 * 1024);
        class Stream implements Flow.Subscription {
            boolean cancelled;
            @Override public void request(long count) { assertEquals(1, count); }
            @Override public void cancel() { cancelled = true; }
        }
        var source = new Stream();
        input.onSubscribe(source);
        input.onNext(List.of(ByteBuffer.allocate(256 * 1024)));
        assertFalse(source.cancelled);
        input.onNext(List.of(ByteBuffer.allocate(1)));
        assertTrue(source.cancelled);
        input.onComplete();
        var ex = assertThrows(ExecutionException.class, () -> input.getBody().toCompletableFuture().get());
        assertInstanceOf(IOException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("size limit"));
        assertInstanceOf(OnvifClient.ResponseTooLargeException.class, ex.getCause());
        var peer = new Peer();
        peer.pending.add(CompletableFuture.failedFuture(ex.getCause()));
        var client = peer.client(Duration.ofSeconds(1));
        assertThrows(OnvifClient.ResponseTooLargeException.class, () -> client.pullLosslessV1(SUB, WAIT, 10, null));
        assertEquals(1, peer.requests.size());
    }
}
