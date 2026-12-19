package io.github.lunasaw.onvif.server;

import com.sun.net.httpserver.HttpExchange;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** RFC 7616 SHA-256, qop=auth. Challenges belong to one boot and one endpoint. */
final class DigestAccess {
    private static final Pattern FIELD = Pattern.compile("\\s*([\\w-]+)\\s*=\\s*(?:\"([^\"\\\\]*)\"|([^,\\s]+))\\s*(?:,|$)");
    private record Challenge(long deadline, long count) {}
    private final Map<String, Challenge> pending = new LinkedHashMap<>();
    private final String realm;
    private final String user;
    private final String ha1;

    DigestAccess(OnvifServer.Config c, UUID id) {
        realm = "onvif-" + id;
        user = c.username();
        if (user == null || !user.matches("[a-zA-Z0-9@._-]{1,128}")) throw new IllegalArgumentException("Digest username required");
        ha1 = hash(user + ":" + realm + ":" + c.password());
    }

    synchronized boolean authorize(HttpExchange exchange) {
        long now = System.nanoTime();
        pending.values().removeIf(c -> now - c.deadline >= 0);
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.length() <= 4096 && header.regionMatches(true, 0, "Digest ", 0, 7)
                && verify(header.substring(7), exchange.getRequestURI().toASCIIString())) return true;
        if (pending.size() >= 256) pending.remove(pending.keySet().iterator().next());
        String nonce = UUID.randomUUID().toString();
        pending.put(nonce, new Challenge(now + 60_000_000_000L, 0));
        exchange.getResponseHeaders().set("WWW-Authenticate", "Digest realm=\"" + realm + "\", nonce=\"" + nonce
            + "\", algorithm=SHA-256, qop=\"auth\", charset=UTF-8");
        return false;
    }

    private boolean verify(String header, String uri) {
        var fields = new HashMap<String, String>();
        var m = FIELD.matcher(header);
        while (m.regionStart() < header.length()) {
            if (!m.lookingAt() || fields.put(m.group(1).toLowerCase(Locale.ROOT),
                    m.group(2) == null ? m.group(3) : m.group(2)) != null) return false;
            m.region(m.end(), header.length());
        }
        String nonce = fields.get("nonce"), nc = fields.getOrDefault("nc", ""), client = fields.getOrDefault("cnonce", "");
        var challenge = pending.get(nonce);
        if (challenge == null || !uri.equals(fields.get("uri")) || !realm.equals(fields.get("realm"))
                || !user.equals(fields.get("username")) || !"SHA-256".equalsIgnoreCase(fields.get("algorithm"))
                || !"auth".equals(fields.get("qop")) || !nc.matches("[0-9a-fA-F]{8}") || client.isBlank()
                || Long.parseLong(nc, 16) <= challenge.count) return false;
        String expected = hash(ha1 + ":" + nonce + ":" + nc + ":" + client + ":auth:" + hash("POST:" + uri));
        if (!equal(expected, fields.getOrDefault("response", ""))) return false;
        pending.put(nonce, new Challenge(challenge.deadline, Long.parseLong(nc, 16)));
        return true;
    }

    private static String hash(String input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(xml(input))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
