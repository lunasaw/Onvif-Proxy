package io.github.lunasaw.onvif.server;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import static io.github.lunasaw.onvif.server.OnvifWire.json;

/** Standalone entry point; no framework and no third-party ONVIF library. */
public final class OnvifServerMain {
    private static final Set<String> OPTIONS =
        Set.of("--bind", "--http-port", "--discovery-port", "--main-rtsp", "--sub-rtsp", "--name", "--username", "--replay-rtsp", "--archive-start", "--archive-end", "--record-directory");

    private OnvifServerMain() {}

    public static void main(String[] args) {
        if (args.length == 1 && "--help".equals(args[0])) {
            usage();
            return;
        }
        try {
            run(config(args));
        } catch (IllegalArgumentException | DateTimeParseException ex) {
            System.err.println("Invalid ONVIF server configuration. Use --help for options.");
            System.exit(2);
        } catch (IOException ex) {
            System.err.println("Could not bind the configured ONVIF HTTP or UDP listener.");
            System.exit(1);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void run(OnvifServer.Config config) throws IOException, InterruptedException {
        var stopped = new CountDownLatch(1);
        // Serialize all output lines even if an eager client connects during startup.
        synchronized (System.out) {
            var server = OnvifServer.start(config, System.out::println);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close();
                stopped.countDown();
            }, "onvif-lab-shutdown"));
            System.out.println("{\"event\":\"ready\",\"endpoint\":" + json(server.endpoint().toString())
                + ",\"discovery\":{\"host\":" + json(server.discoveryHost()) + ",\"port\":" + server.discoveryPort()
                + "},\"profiles\":[\"main\",\"sub\"]}");
        }
        stopped.await();
    }

    private static OnvifServer.Config config(String[] args) {
        Map<String, String> options = new HashMap<>();
        boolean multicast = false;
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if ("--multicast".equals(flag) && !multicast) {
                multicast = true;
                continue;
            }
            if (!OPTIONS.contains(flag) || options.containsKey(flag) || i + 1 >= args.length || args[i + 1].startsWith("--"))
                throw new IllegalArgumentException();
            options.put(flag, args[++i]);
        }
        String username = options.get("--username");
        return new OnvifServer.Config(options.getOrDefault("--bind", "127.0.0.1"),
            Integer.parseInt(options.getOrDefault("--http-port", "0")),
            Integer.parseInt(options.getOrDefault("--discovery-port", "0")),
            uri(options, "--main-rtsp"), uri(options, "--sub-rtsp"),
            options.getOrDefault("--name", "Synthetic Camera"), username,
            username == null ? null : System.getenv("ONVIF_LAB_PASSWORD"), multicast,
            options.containsKey("--replay-rtsp") ? uri(options, "--replay-rtsp") : null,
            instant(options, "--archive-start"), instant(options, "--archive-end"),
            options.containsKey("--record-directory") ? Path.of(options.get("--record-directory")) : null);
    }

    private static Instant instant(Map<String, String> options, String name) {
        return options.containsKey(name) ? Instant.parse(options.get(name)) : null;
    }

    private static URI uri(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null) throw new IllegalArgumentException();
        return URI.create(value);
    }

    private static void usage() {
        System.out.println("""
            ONVIF Camera Server
              --main-rtsp URI --sub-rtsp URI          required local RTSP endpoints
              --bind IPV4                             default 127.0.0.1
              --http-port PORT --discovery-port PORT  0 chooses an ephemeral port
              --replay-rtsp URI                       optional external replay fixture; read-only catalog
              --archive-start UTC --archive-end UTC   optional indexed bounds for the configured archive
              --record-directory DIR                  opt-in one synthetic capture; requires authentication + replay RTSP
              --name NAME                             default Synthetic Camera
              --username NAME                         enables WS-Security; set ONVIF_LAB_PASSWORD
              --multicast                             UDP 3702 on an explicitly isolated private IPv4 interface
            """);
    }
}
