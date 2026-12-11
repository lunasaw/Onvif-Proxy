import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;
import io.github.lunasaw.onvif.server.OnvifServerGroup;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;

public class SharedTransportCheck {
    private static final URI MAIN = URI.create("rtsp://127.0.0.1:8554/live");
    private static final URI SUB = URI.create("rtsp://127.0.0.1:8554/sub");
    private static final Duration DISCOVERY_TIMEOUT = Duration.ofMillis(500);

    public static void main(String[] args) throws Exception {
        var first = new OnvifServer.Identity(UUID.randomUUID(), "camera-a");
        var second = new OnvifServer.Identity(UUID.randomUUID(), "camera-b");
        var client = new OnvifClient(Duration.ofSeconds(2));
        try (var group = new OnvifServerGroup(0, 2, 2)) {
            try (var a = group.start(config("A"), first, ignored -> {});
                 var b = group.start(config("B"), second, ignored -> {})) {
                check(a.endpoint().getPort() == b.endpoint().getPort(), "one shared HTTP listener");
                check(!a.endpoint().getPath().equals(b.endpoint().getPath()), "distinct device paths");
                check(a.discoveryPort() != b.discoveryPort(), "distinct unicast discovery targets");
                checkIdentity(a, first);
                checkIdentity(b, second);
                check(client.deviceInformation(a.endpoint(), null).model().equals("A"), "SOAP A");
                check(client.deviceInformation(b.endpoint(), null).model().equals("B"), "SOAP B");
                check(client.open(a.endpoint(), null).resolve("main", null).equals(MAIN), "routed Media1 A");
                check(client.open(b.endpoint(), null).resolve("sub", null).equals(SUB), "routed Media1 B");
                try {
                    group.start(config("C"), new OnvifServer.Identity(UUID.randomUUID(), "C"), ignored -> {});
                    throw new AssertionError("capacity not enforced");
                } catch (IllegalStateException expected) {}
                var oldDiscovery = a.discoveryPort();
                a.close();
                check(new Discovery().unicast(new InetSocketAddress("127.0.0.1", oldDiscovery), DISCOVERY_TIMEOUT).isEmpty(),
                    "closed discovery port");
                checkIdentity(b, second);
                try {
                    client.deviceInformation(a.endpoint(), null);
                    throw new AssertionError("closed HTTP route still works");
                } catch (java.io.IOException expected) {}
                try (var replacement = group.start(config("A"), first, ignored -> {})) {
                    checkIdentity(replacement, first);
                }
            }
        }
        System.out.println("PASS grouped shared HTTP and discovery lifecycle, identity, isolation, capacity");
    }
    private static OnvifServer.Config config(String name) {
        return new OnvifServer.Config("127.0.0.1", 0, 0, MAIN, SUB, name, null, null, false);
    }
    private static void checkIdentity(OnvifServer server, OnvifServer.Identity identity) throws Exception {
        var replies = new Discovery().unicast(new InetSocketAddress(server.discoveryHost(), server.discoveryPort()), DISCOVERY_TIMEOUT);
        check(replies.size() == 1 && replies.get(0).deviceService().equals(server.endpoint())
            && replies.get(0).endpointId().equals("urn:uuid:" + identity.endpointId()), "discovery identity");
    }
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
