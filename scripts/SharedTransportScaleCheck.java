import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;
import io.github.lunasaw.onvif.server.OnvifServerGroup;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class SharedTransportScaleCheck {
    private static final int PROBES = 32;
    private static final int SOAP_WORKERS = 16;
    private static final URI RTSP = URI.create("rtsp://127.0.0.1:8554/lab");
    private record Camera(OnvifServer server, OnvifServer.Identity identity, InetSocketAddress discovery) {}

    public static void main(String[] args) throws Exception {
        int count = args.length > 0 ? Integer.parseInt(args[0]) : 1000;
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 10;
        if (count < 1 || count > 1024 || rounds < 1 || rounds > 60) throw new IllegalArgumentException();
        var client = new OnvifClient(Duration.ofSeconds(4));
        var discovery = new Discovery();
        var pool = Executors.newFixedThreadPool(PROBES);
        var cameras = new ArrayList<Camera>();
        try {
            try (var group = new OnvifServerGroup(0, count, SOAP_WORKERS)) {
                long started = System.nanoTime();
                for (int i = 0; i < count; i++) {
                    String name = "group-scale-camera-" + i;
                    var id = new OnvifServer.Identity(UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)), name);
                    var cfg = new OnvifServer.Config("127.0.0.1", 0, 0, RTSP, RTSP, name, null, null, false);
                    var server = group.start(cfg, id, ignored -> {});
                    cameras.add(new Camera(server, id, new InetSocketAddress("127.0.0.1", server.discoveryPort())));
                }
                long startupEnd = System.nanoTime();
                check(cameras.stream().map(Camera::discovery).distinct().count() == count, "unique UDP binds");
                check(cameras.stream().allMatch(c -> c.server.endpoint().getPort() == group.httpPort()), "single HTTP bind");
                List<String> eprs = batch(pool, cameras, c -> {
                    var found = discovery.unicast(c.discovery, Duration.ofMillis(500));
                    check(found.size() == 1 && found.get(0).deviceService().equals(c.server.endpoint()), "Discovery XAddr " + c.identity);
                    check(found.get(0).endpointId().equals("urn:uuid:" + c.identity.endpointId()), "Discovery EPR " + c.identity);
                    var info = client.deviceInformation(c.server.endpoint(), null);
                    check(info.serial().equals(c.identity.serialNumber()) && info.model().equals(c.identity.serialNumber()), "SOAP identity " + c.identity);
                    return found.get(0).endpointId();
                });
                check(eprs.stream().distinct().count() == count, "unique wire EPRs");
                long discoveryEnd = System.nanoTime();
                long slowestSweep = 0;
                for (int round = 0; round < rounds; round++) {
                    long t = System.nanoTime();
                    batch(pool, cameras, c -> {
                        check(!client.deviceUtcTime(c.server.endpoint()).isBlank(), "SOAP health");
                        return true;
                    });
                    long elapsed = System.nanoTime() - t;
                    slowestSweep = Math.max(slowestSweep, elapsed);
                    TimeUnit.NANOSECONDS.sleep(Math.max(0, TimeUnit.SECONDS.toNanos(1) - elapsed));
                }
                System.out.printf("cameras=%d unique discovery=%d SOAP identity=%d SOAP polls=%d "
                        + "start=%.3fs discovery+identity=%.3fs max sweep=%.3fs JVM threads=%d%n",
                    count, eprs.size(), count, count * rounds, (startupEnd - started) / 1e9,
                    (discoveryEnd - startupEnd) / 1e9, slowestSweep / 1e9, Thread.getAllStackTraces().size());
            }
            batch(pool, cameras, c -> {
                check(discovery.unicast(c.discovery, Duration.ofMillis(100)).isEmpty(), "released UDP " + c.discovery);
                return true;
            });
            try {
                client.deviceInformation(cameras.get(0).server.endpoint(), null);
                throw new AssertionError("HTTP still answered after group close");
            } catch (java.io.IOException expected) {}
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (groupThreads() != 0 && System.nanoTime() < deadline) Thread.sleep(25);
            check(groupThreads() == 0, "group thread leak");
            System.out.printf("released UDP=%d; shared HTTP closed; named group/dispatch threads=0%n", count);
        } finally {
            pool.shutdownNow();
        }
    }

    private interface Probe<T> { T run(Camera camera) throws Exception; }

    private static <T> List<T> batch(java.util.concurrent.ExecutorService pool, List<Camera> cameras, Probe<T> probe)
            throws Exception {
        var work = new ArrayList<Callable<T>>();
        for (Camera camera : cameras) work.add(() -> probe.run(camera));
        var results = new ArrayList<T>();
        for (var future : pool.invokeAll(work, 90, TimeUnit.SECONDS)) results.add(future.get());
        return results;
    }

    private static long groupThreads() {
        return Thread.getAllStackTraces().keySet().stream().map(Thread::getName)
            .filter(name -> name.startsWith("onvif-group-") || name.equals("HTTP-Dispatcher")).count();
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
