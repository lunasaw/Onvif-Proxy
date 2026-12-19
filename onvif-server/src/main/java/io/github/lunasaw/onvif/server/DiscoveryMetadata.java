package io.github.lunasaw.onvif.server;

import java.net.URI;
import java.util.*;
import org.w3c.dom.Element;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

final class DiscoveryMetadata {
    private static final List<String> FIXED = List.of("onvif://www.onvif.org/type/NetworkVideoTransmitter",
        "onvif://www.onvif.org/name/Voglander-Lab", "onvif://www.onvif.org/hardware/ONVIF-MEDIA1-LAB");
    private final String epr;
    private final long instance = System.currentTimeMillis();
    private List<String> scopes;
    private long version, sequence;

    DiscoveryMetadata(UUID id, List<String> scopes) {
        epr = "urn:uuid:" + id;
        update(scopes);
    }

    synchronized boolean update(List<String> configured) {
        Set<String> next = new LinkedHashSet<>(FIXED);
        if (configured.size() > 16) throw new IllegalArgumentException();
        for (String scope : configured) {
            URI uri = URI.create(scope);
            if (scope.length() > 200 || uri.getHost() == null || !"onvif".equals(uri.getScheme()) || uri.getRawUserInfo() != null
                    || uri.getRawFragment() != null || uri.getRawQuery() != null || !uri.normalize().equals(uri))
                throw new IllegalArgumentException("Invalid discovery scope");
            next.add(uri.toASCIIString());
        }
        if (List.copyOf(next).equals(scopes)) return false;
        scopes = List.copyOf(next);
        version++;
        return true;
    }

    synchronized Reply read() {
        var body = new StringBuilder("<tds:GetScopesResponse>");
        for (var scope : scopes) body.append("<tds:Scopes>").append(element("tt:ScopeDef", FIXED.contains(scope) ? "Fixed" : "Configurable"))
            .append(element("tt:ScopeItem", scope)).append("</tds:Scopes>");
        return success(body + "</tds:GetScopesResponse>");
    }

    synchronized byte[] reply(Element root, URI endpoint) {
        Element op = operation(root);
        String ns = op == null ? "" : op.getNamespaceURI();
        if (!DISCOVERY.equals(ns) && !DISCOVERY11.equals(ns)) return null;
        String addressing = DISCOVERY.equals(ns) ? WSA : WSA10;
        Element header = child(root, S, "Header");
        String id = value(header, addressing, "MessageID");
        if (id.isBlank() || id.length() > 128 || !(ns + "/" + op.getLocalName()).equals(value(header, addressing, "Action"))) return null;
        if (tag(op, ns, "Resolve")) {
            if (!epr.equals(value(child(op, addressing, "EndpointReference"), addressing, "Address"))) return null;
        } else if (tag(op, ns, "Probe")) {
            for (String type : value(op, ns, "Types").strip().split("\\s+")) {
                String local = type.substring(type.indexOf(':') + 1);
                if (!local.isEmpty() && !List.of("Device", "NetworkVideoTransmitter").contains(local)) return null;
            }
            Element filter = child(op, ns, "Scopes");
            if (filter != null) {
                String match = filter.getAttribute("MatchBy");
                boolean exact = match.equals(ns + "/strcmp0");
                if (!exact && !match.isEmpty() && !match.equals(ns + "/rfc3986") && !match.equals(ns + "/rfc2396")) return null;
                String list = filter.getTextContent().strip();
                if (!list.isEmpty()) for (String s : list.split("\\s+")) {
                    if (scopes.stream().noneMatch(v -> v.equals(s) || !exact && v.startsWith(s.endsWith("/") ? s : s + "/"))) return null;
                }
            }
        } else return null;
        return packet(ns, addressing, op.getLocalName() + "Matches", id, endpoint);
    }

    synchronized byte[] notice(boolean hello, URI endpoint) {
        return packet(DISCOVERY, WSA, hello ? "Hello" : "Bye", null, endpoint);
    }

    private byte[] packet(String ns, String addressing, String action, String requestId, URI endpoint) {
        String body = "<a:EndpointReference>" + element("a:Address", epr) + "</a:EndpointReference>"
            + "<d:Types>dn:NetworkVideoTransmitter</d:Types>" + element("d:Scopes", String.join(" ", scopes))
            + element("d:XAddrs", endpoint.toASCIIString()) + element("d:MetadataVersion", Long.toString(version));
        if (requestId != null) {
            String item = action.substring(0, action.length() - 2);
            body = "<d:" + item + ">" + body + "</d:" + item + ">";
        }
        return xml("<s:Envelope xmlns:s=\"" + S + "\" xmlns:a=\"" + addressing + "\" xmlns:d=\"" + ns
            + "\" xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\"><s:Header>"
            + element("a:MessageID", "urn:uuid:" + UUID.randomUUID())
            + (requestId == null ? element("a:To", "urn:schemas-xmlsoap-org:ws:2005:04:discovery") : element("a:RelatesTo", requestId))
            + element("a:Action", ns + "/" + action) + "<d:AppSequence InstanceId=\"" + instance + "\" MessageNumber=\""
            + (++sequence) + "\"/></s:Header><s:Body><d:" + action + ">" + body + "</d:" + action + "></s:Body></s:Envelope>");
    }
}
