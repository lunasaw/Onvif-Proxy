package io.github.lunasaw.onvif.client;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.stream.Collectors;

public final class OnvifClientMain {
    private OnvifClientMain() {}

    public static void main(String[] args) {
        try {
            if (args.length == 0 || "--help".equals(args[0])) {
                System.out.println("Usage: discover IPV4 PORT [MS] | inspect DEVICE_URI [PROFILE] | capabilities DEVICE_URI | uri MEDIA_URI TOKEN");
                return;
            }
            switch (args[0]) {
                case "discover" -> {
                    require(args.length >= 3 && args.length <= 4);
                    if (!args[1].matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
                        throw new IllegalArgumentException("Discovery target must be an IPv4 literal");
                    }
                    var peer = new InetSocketAddress(InetAddress.getByName(args[1]), Integer.parseInt(args[2]));
                    var found = new Discovery().unicast(peer, Duration.ofMillis(args.length == 4 ? Long.parseLong(args[3]) : 700));
                    System.out.println(found.stream().map(v -> "{\"endpointId\":" + json(v.endpointId())
                        + ",\"endpoint\":" + json(safeUri(v.deviceService())) + "}").collect(Collectors.joining(",","[","]")));
                }
                case "inspect" -> {
                    require(args.length == 2 || args.length == 3);
                    var uri = URI.create(args[1]);
                    var client = new OnvifClient();
                    var credentials = credentials();
                    var device = client.deviceInformation(uri, credentials);
                    var session = client.open(uri, credentials);
                    String profiles = session.profiles().stream().map(v -> "{\"token\":" + json(v.token())
                        + ",\"name\":" + json(v.name()) + ",\"codec\":" + json(v.codec()) + ",\"width\":" + json(v.width())
                        + ",\"height\":" + json(v.height()) + "}").collect(Collectors.joining(",","[","]"));
                    String stream = args.length == 3 ? ",\"streamUri\":" + json(safeUri(session.resolve(args[2], credentials))) : "";
                    System.out.println("{\"model\":" + json(device.model()) + ",\"mediaEndpoint\":" + json(safeUri(session.mediaEndpoint()))
                        + ",\"profiles\":" + profiles + stream + "}");
                }
                case "capabilities" -> {
                    require(args.length == 2);
                    var uri = new OnvifClient().mediaCapability(URI.create(args[1]), credentials());
                    System.out.println("{\"mediaEndpoint\":" + uri.map(v -> json(safeUri(v))).orElse("null") + "}");
                }
                case "uri" -> {
                    require(args.length == 3);
                    var uri = new OnvifClient().streamUri(URI.create(args[1]), args[2], credentials());
                    System.out.println("{\"streamUri\":" + json(safeUri(uri)) + "}");
                }
                default -> throw new IllegalArgumentException("Unknown command; use --help");
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            // Do not echo an address that may have userinfo or query tokens in error messages.
            String message = error instanceof OnvifClient.OnvifException ? error.getMessage() : error.getClass().getSimpleName();
            System.err.println("ONVIF request failed: " + message);
            System.exit(2);
        }
    }

    private static OnvifClient.Credentials credentials() {
        String name = System.getenv("ONVIF_USERNAME");
        return name == null || name.isBlank() ? null : new OnvifClient.Credentials(name,
            System.getenv().getOrDefault("ONVIF_PASSWORD", ""));
    }

    private static String safeUri(URI uri) {
        String raw = uri.toASCIIString();
        return uri.getRawQuery() == null ? raw : raw.substring(0, raw.indexOf('?'));
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid command arguments; use --help");
    }

    private static String json(String value) {
        var result = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') result.append('\\').append(c);
            else if (c < 0x20) result.append(String.format("\\u%04x", (int)c));
            else result.append(c);
        }
        return result.append('"').toString();
    }
}
