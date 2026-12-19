package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** Sends one WS-Discovery probe, with no subnet sweep or unsolicited follow-up. */
public final class Discovery {
    private static final String ADDRESSING = "http://schemas.xmlsoap.org/ws/2004/08/addressing";
    private static final String WSD = "http://schemas.xmlsoap.org/ws/2005/04/discovery";
    private static final int PACKET_LIMIT = 8192;
    public record Camera(String endpointId, URI deviceService, String scopes) {}

    public List<Camera> unicast(InetSocketAddress endpoint, Duration timeout) throws IOException {
        return unicast(endpoint, timeout, List.of(), null);
    }

    /** Scoped Probe or exact EPR Resolve against one assigned peer. */
    public List<Camera> unicast(InetSocketAddress endpoint, Duration timeout, List<URI> scopes, UUID resolve) throws IOException {
        if (scopes.size() > 16 || resolve != null && !scopes.isEmpty()
                || scopes.stream().anyMatch(v -> !v.isAbsolute() || v.toASCIIString().length() > 200))
            throw new IllegalArgumentException("Invalid discovery filter");
        if (endpoint == null || !(endpoint.getAddress() instanceof Inet4Address) || endpoint.getAddress().isMulticastAddress()
            || endpoint.getAddress().isAnyLocalAddress() || endpoint.getPort() == 0) {
            throw new IllegalArgumentException("Discovery requires one explicit IPv4 peer and UDP port");
        }
        return probe(endpoint, null, timeout, scopes, resolve);
    }

    /** Only the explicitly supplied local IPv4 interface receives the outbound multicast probe. */
    public List<Camera> multicast(Inet4Address local, Duration timeout) throws IOException {
        var iface = NetworkInterface.getByInetAddress(local);
        if (iface == null || !iface.isUp() || iface.isLoopback() || !iface.supportsMulticast()) {
            throw new IllegalArgumentException("Choose a multicast-enabled isolated LAN interface");
        }
        return probe(new InetSocketAddress(InetAddress.getByAddress(new byte[]{(byte)239,(byte)255,(byte)255,(byte)250}),3702), local, timeout, List.of(), null);
    }

    private List<Camera> probe(InetSocketAddress target, Inet4Address local, Duration timeout, List<URI> scopes, UUID resolve) throws IOException {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(10)) > 0) {
            throw new IllegalArgumentException("Discovery timeout must be between zero and ten seconds");
        }
        String id = "urn:uuid:" + UUID.randomUUID();
        String action = resolve == null ? "Probe" : "Resolve";
        String filter = scopes.isEmpty() ? "" : "<d:Scopes>" + Xml.escape(scopes.stream().map(URI::toASCIIString)
            .collect(java.util.stream.Collectors.joining(" "))) + "</d:Scopes>";
        String request = resolve == null ? "<d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types>" + filter + "</d:Probe>"
            : "<d:Resolve><a:EndpointReference><a:Address>urn:uuid:" + resolve + "</a:Address></a:EndpointReference></d:Resolve>";
        byte[] envelope = ("<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\""
            + " xmlns:a=\"" + ADDRESSING + "\" xmlns:d=\"" + WSD + "\""
            + " xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">"
            + "<s:Header><a:MessageID>" + id + "</a:MessageID><a:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</a:To>"
            + "<a:Action>" + WSD + "/" + action + "</a:Action></s:Header>"
            + "<s:Body>" + request + "</s:Body></s:Envelope>")
            .getBytes(StandardCharsets.UTF_8);
        long deadline = System.nanoTime() + timeout.toNanos();
        var found = new LinkedHashMap<String, Camera>();
        try (var socket = new MulticastSocket(null)) {
            socket.bind(new InetSocketAddress(local, 0));
            if (local != null) {
                socket.setNetworkInterface(NetworkInterface.getByInetAddress(local));
                socket.setTimeToLive(1);
            }
            socket.send(new DatagramPacket(envelope,envelope.length,target));
            byte[] data = new byte[PACKET_LIMIT];
            while (found.size() < 128) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                socket.setSoTimeout((int)Math.max(1, remaining / 1_000_000));
                var packet = new DatagramPacket(data, data.length);
                try { socket.receive(packet); }
                catch (SocketTimeoutException expired) { break; }
                if (local == null && (!target.getAddress().equals(packet.getAddress()) || target.getPort() != packet.getPort())) continue;
                if (packet.getLength() >= data.length) continue;
                try {
                    var root = Xml.parse(Arrays.copyOf(data,packet.getLength()));
                    if (!id.equals(Xml.text(root,"RelatesTo"))) continue;
                    for (var match : Xml.elements(root,WSD,action + "Match",32)) {
                        String endpointId = Xml.text(match,"Address");
                        if (resolve != null && !endpointId.equals("urn:uuid:" + resolve)) continue;
                        for (String part : Xml.text(match,"XAddrs").split("\\s+")) {
                            try {
                                URI uri = URI.create(part);
                                if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null) continue;
                                found.putIfAbsent(uri.toASCIIString(), new Camera(endpointId,uri,Xml.text(match,"Scopes")));
                            } catch (IllegalArgumentException ignored) { /* Ignore malformed advertised addresses. */ }
                            if (found.size() >= 128) break;
                        }
                        if (found.size() >= 128) break;
                    }
                } catch (IOException ignored) { /* Ignore unrelated or malformed UDP traffic. */ }
            }
        }
        return List.copyOf(found.values());
    }
}
