package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/** Strict RFC 7616 challenge subset. A fresh challenge per call avoids shared nonce counters. */
final class DigestHeader {
    private static final Pattern FIELD = Pattern.compile("\\s*([\\w-]+)\\s*=\\s*(?:\"([^\"\\\\]*)\"|([^,\\s]+))\\s*(?:,|$)");
    private DigestHeader() {}

    static String create(String challenge, OnvifClient.Credentials auth, URI uri) throws IOException {
        if (!challenge.regionMatches(true, 0, "Digest ", 0, 7) || challenge.length() > 4096
                || !auth.username().matches("[a-zA-Z0-9@._-]{1,128}")) throw new IOException("Unsupported Digest challenge");
        var m = FIELD.matcher(challenge).region(7, challenge.length());
        Map<String, String> fields = new HashMap<>();
        while (m.regionStart() < challenge.length()) {
            if (!m.lookingAt() || fields.put(m.group(1).toLowerCase(Locale.ROOT),
                    m.group(2) == null ? m.group(3) : m.group(2)) != null) throw new IOException("Invalid Digest challenge");
            m.region(m.end(), challenge.length());
        }
        String realm = fields.get("realm"), nonce = fields.get("nonce"), client = UUID.randomUUID().toString();
        if (realm == null || nonce == null || !"SHA-256".equalsIgnoreCase(fields.get("algorithm"))
                || !"auth".equals(fields.get("qop"))) throw new IOException("Unsupported Digest challenge");
        String path = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        String digest = hash(hash(auth.username() + ":" + realm + ":" + auth.password()) + ":" + nonce
            + ":00000001:" + client + ":auth:" + hash("POST:" + path));
        return "Digest username=\"" + auth.username() + "\", realm=\"" + realm + "\", uri=\"" + path
            + "\", algorithm=SHA-256, qop=auth, nc=00000001, nonce=\"" + nonce + "\", cnonce=\"" + client
            + "\", response=\"" + digest + "\"" + (fields.containsKey("opaque") ? ", opaque=\"" + fields.get("opaque") + "\"" : "");
    }
    private static String hash(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
