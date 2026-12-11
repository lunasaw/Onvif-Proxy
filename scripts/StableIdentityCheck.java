import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;

public class StableIdentityCheck {
    private static final URI RTSP = URI.create("rtsp://127.0.0.1:8554/live");
    private static final Duration WAIT = Duration.ofMillis(300);

    public static void main(String[] args) throws Exception {
        var a = new OnvifServer.Identity(UUID.fromString("f26d504e-b7d1-45cd-87c2-eccab7b9054c"), "lab-camera-a");
        var b = new OnvifServer.Identity(UUID.fromString("59fdc453-bd47-4a36-b4fc-9b16df51f85e"), "lab-camera-b");
        checkInvalid(new UUID(0, 0), "present");
        checkInvalid(null, "present");
        checkInvalid(a.endpointId(), null);
        checkInvalid(a.endpointId(), "bad serial");
        checkInvalid(a.endpointId(), "x".repeat(129));
        IdentityOnWire first;
        try (var legacy = OnvifServer.start(config(), ignored -> {});
             var one = OnvifServer.start(config(), a, ignored -> {});
             var two = OnvifServer.start(config(), b, ignored -> {})) {
            var old = get(legacy);
            check(old.endpointId.startsWith("urn:uuid:") && old.serial.matches("[0-9a-f]{12}"), "legacy wire format");
            first = get(one);
            check(first.equals(wire(a)), "first configurable identity");
            check(get(two).equals(wire(b)) && !get(two).equals(first), "second configurable identity remains distinct");
        }
        try (var restarted = OnvifServer.start(config(), a, ignored -> {})) {
            check(get(restarted).equals(first), "identity survives restart");
        }
        System.out.println("PASS legacy and two explicit ONVIF identities, stable across restart");
    }

    private record IdentityOnWire(String endpointId, String serial) {}

    private static IdentityOnWire wire(OnvifServer.Identity identity) {
        return new IdentityOnWire("urn:uuid:" + identity.endpointId(), identity.serialNumber());
    }

    private static IdentityOnWire get(OnvifServer server) throws Exception {
        var cameras = new Discovery().unicast(new InetSocketAddress(server.discoveryHost(), server.discoveryPort()), WAIT);
        check(cameras.size() == 1 && cameras.get(0).deviceService().equals(server.endpoint()), "matching discovery XAddr");
        return new IdentityOnWire(cameras.get(0).endpointId(),
            new OnvifClient(WAIT.multipliedBy(8)).deviceInformation(server.endpoint(), null).serial());
    }

    private static OnvifServer.Config config() {
        return new OnvifServer.Config("127.0.0.1", 0, 0, RTSP, RTSP, "TestCamera", null, null, false);
    }

    private static void checkInvalid(UUID id, String serial) {
        try {
            new OnvifServer.Identity(id, serial);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("accepted invalid identity");
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
