package io.github.lunasaw.onvif.server;

import com.sun.net.httpserver.HttpExchange;
import org.w3c.dom.Element;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import static io.github.lunasaw.onvif.server.OnvifWire.*;
import static io.github.lunasaw.onvif.server.MediaProvider.*;

final class OnvifMedia {
    static final String SECOND = "/onvif/media2_service", IMAGE = "/onvif/imaging_service", JPEG = "/onvif/snapshot/";
    private final MediaProvider provider;
    private final String address, bind;
    private record Lease(String token, long expires) {}
    private final Map<String, Lease> leases = new HashMap<>();

    OnvifMedia(MediaProvider provider, String address, String bind) {
        this.provider = provider;
        this.address = address;
        this.bind = bind;
    }

    Reply dispatch(String path, Element op) {
        if (IMAGE.equals(path)) return image(op);
        boolean second = SECOND.equals(path);
        String ns = second ? MEDIA2 : MEDIA;
        if (!ns.equals(op.getNamespaceURI())) return fault(400, "Wrong media service");
        String prefix = second ? "tr2:" : "trt:";
        String method = op.getLocalName();
        var profiles = provider.profiles().stream().filter(p -> second || p.encoding().equals("H264")).toList();
        String token = value(op, ns, "ProfileToken");
        String config = value(op, ns, "ConfigurationToken");
        if (second && method.equals("GetProfiles")) token = value(op, ns, "Token");
        if (method.equals("SetVideoEncoderConfiguration")) {
            Element settings = child(op, ns, "Configuration");
            if (settings == null) return fault(400, "Missing configuration");
            config = settings.getAttribute("token");
            if (config.isEmpty()) return fault(400, "Missing configuration token");
        }
        if (method.equals("GetProfiles") && second) {
            var types = op.getElementsByTagNameNS(MEDIA2, "Type");
            for (int i = 0; i < types.getLength(); i++)
                if (!Set.of("All", "VideoSource", "VideoEncoder", "PTZ").contains(types.item(i).getTextContent().strip()))
                    return fault(400, "Unsupported profile type");
        }
        StringBuilder body = new StringBuilder();
        int matched = 0;
        for (Profile p : profiles) {
            if (!token.isEmpty() && !token.equals(p.token()) || !config.isEmpty() && !config.equals("encoder-" + p.token())) continue;
            matched++;
            switch (method) {
                case "GetProfiles" -> body.append(profile(p, second, op));
                case "GetProfile" -> {
                    if (second || token.isBlank()) return fault(400, "Profile token required");
                    body.append(profile(p, false, op));
                }
                case "GetVideoEncoderConfigurations" -> body.append(encoder(prefix + "Configurations", p, second));
                case "GetVideoEncoderConfiguration" -> {
                    if (second || config.isBlank()) return fault(400, "Configuration token required");
                    body.append(encoder("trt:Configuration", p, false));
                }
                case "GetVideoEncoderConfigurationOptions" -> {
                    if (second || matched == 1) body.append(options(p, second, token.isEmpty() && config.isEmpty() ? profiles : List.of(p)));
                }
                case "SetVideoEncoderConfiguration" -> set(p, child(op, ns, "Configuration"), second);
                case "GetStreamUri", "GetSnapshotUri" -> {
                    if (token.isEmpty()) return fault(400, "Profile token required");
                    boolean jpeg = method.equals("GetSnapshotUri");
                    String uri;
                    if (jpeg) uri = grant(token);
                    else {
                        if (second && !List.of("RTSP", "RtspUnicast").contains(value(op, ns, "Protocol")))
                            return fault(400, "Unsupported protocol");
                        if (!second) {
                            Element setup = child(op, MEDIA, "StreamSetup");
                            if (!"RTP-Unicast".equals(value(setup, TYPES, "Stream"))
                                    || !"RTSP".equals(value(child(setup, TYPES, "Transport"), TYPES, "Protocol")))
                                return fault(400, "Unsupported stream setup");
                        }
                        var stream = provider.stream(token);
                        OnvifServer.source(stream, bind);
                        uri = stream.toASCIIString();
                    }
                    body.append(second ? element("tr2:Uri", uri) : "<trt:MediaUri>" + element("tt:Uri", uri)
                        + element("tt:InvalidAfterConnect", Boolean.toString(jpeg)) + "<tt:InvalidAfterReboot>true</tt:InvalidAfterReboot>"
                        + element("tt:Timeout", jpeg ? "PT30S" : "PT0S") + "</trt:MediaUri>");
                }
                default -> { return fault(400, "Unsupported media operation"); }
            }
        }
        if (matched == 0 && !(token.isEmpty() && config.isEmpty() && method.equals("GetProfiles")))
            return fault(400, "Unknown profile or configuration");
        return wrap(prefix + method, body.toString());
    }

    private static Reply wrap(String method, String content) {
        return success("<" + method + "Response>" + content + "</" + method + "Response>");
    }

    private static String profile(Profile p, boolean second, Element op) {
        String tag = (second ? "tr2:" : "trt:") + (op.getLocalName().equals("GetProfile") ? "Profile" : "Profiles");
        String prefix = second ? "tr2:" : "tt:";
        String sourceTag = second ? "tr2:VideoSource" : "tt:VideoSourceConfiguration";
        String encTag = second ? "tr2:VideoEncoder" : "tt:VideoEncoderConfiguration";
        Set<String> include = new HashSet<>();
        var types = op.getElementsByTagNameNS(MEDIA2, "Type");
        for (int i = 0; i < types.getLength(); i++) include.add(types.item(i).getTextContent().strip());
        boolean all = !second || include.isEmpty() || include.contains("All");
        String source = "<" + sourceTag + " token=\"source-" + esc(p.source()) + "\">" + element("tt:Name", p.source())
            + "<tt:UseCount>2</tt:UseCount>" + element("tt:SourceToken", p.source())
            + "<tt:Bounds x=\"0\" y=\"0\" width=\"640\" height=\"360\"/></" + sourceTag + ">";
        return "<" + tag + " token=\"" + esc(p.token()) + "\" fixed=\"true\">" + element(prefix + "Name", p.token())
            + (second ? "<tr2:Configurations>" : "") + (all || include.contains("VideoSource") ? source : "")
            + (all || include.contains("VideoEncoder") ? encoder(encTag, p, second) : "")
            + (all || include.contains("PTZ") ? OnvifPtz.configuration(second ? "tr2:PTZ" : "tt:PTZConfiguration", p.source()) : "")
            + (second ? "</tr2:Configurations>" : "") + "</" + tag + ">";
    }

    private static String size(Profile p) {
        return element("tt:Width", "" + p.width()) + element("tt:Height", "" + p.height());
    }

    private static String encoder(String tag, Profile p, boolean second) {
        return "<" + tag + " token=\"encoder-" + esc(p.token()) + "\"" + (second ? " GovLength=\"" + p.fps() + "\" Profile=\"Main\"" : "")
            + ">" + element("tt:Name", p.token()) + "<tt:UseCount>1</tt:UseCount>" + element("tt:Encoding", p.encoding())
            + "<tt:Resolution>" + size(p) + "</tt:Resolution>" + (second ? "" : "<tt:Quality>5</tt:Quality>")
            + "<tt:RateControl>" + element("tt:FrameRateLimit", "" + p.fps())
            + (second ? "" : "<tt:EncodingInterval>1</tt:EncodingInterval>") + element("tt:BitrateLimit", "" + p.bitrate())
            + "</tt:RateControl>" + (second ? "<tt:Quality>5</tt:Quality>" : "<tt:H264>" + element("tt:GovLength", "" + p.fps())
            + "<tt:H264Profile>Main</tt:H264Profile></tt:H264><tt:Multicast><tt:Address><tt:Type>IPv4</tt:Type>"
            + "<tt:IPv4Address>0.0.0.0</tt:IPv4Address></tt:Address><tt:Port>0</tt:Port><tt:TTL>1</tt:TTL>"
            + "<tt:AutoStart>false</tt:AutoStart></tt:Multicast><tt:SessionTimeout>PT60S</tt:SessionTimeout>")
            + "</" + tag + ">";
    }

    private static String range(String name, int min, int max) {
        return "<tt:" + name + "><tt:Min>" + min + "</tt:Min><tt:Max>" + max + "</tt:Max></tt:" + name + ">";
    }
    private static String options(Profile p, boolean second, List<Profile> list) {
        String rates = range("BitrateRange", 64, 2048);
        String quality = range("QualityRange", 5, 5);
        String sizes = list.stream().map(item -> "<tt:ResolutionsAvailable>" + size(item) + "</tt:ResolutionsAvailable>")
            .distinct().collect(java.util.stream.Collectors.joining());
        if (second) return "<tr2:Options GovLengthRange=\"" + p.fps() + " " + p.fps() + "\" FrameRatesSupported=\""
            + p.fps() + "\" ProfilesSupported=\"Main\">" + element("tt:Encoding", p.encoding()) + quality
            + "<tt:ResolutionsAvailable>" + size(p) + "</tt:ResolutionsAvailable>" + rates + "</tr2:Options>";
        var fps = list.stream().mapToInt(Profile::fps).summaryStatistics();
        String h264 = sizes + range("GovLengthRange", fps.getMin(), fps.getMax())
            + range("FrameRateRange", fps.getMin(), fps.getMax()) + range("EncodingIntervalRange", 1, 1)
            + element("tt:H264ProfilesSupported", "Main");
        return "<trt:Options>" + quality + "<tt:H264>" + h264 + "</tt:H264><tt:Extension><tt:H264>"
            + h264 + rates + "</tt:H264></tt:Extension></trt:Options>";
    }

    private void set(Profile p, Element settings, boolean second) {
        Element rate = child(settings, TYPES, "RateControl");
        if (rate == null || !NetworkService.only(rate, "BitrateLimit", "EncodingInterval", "FrameRateLimit")
                || !NetworkService.only(settings, "Name", "UseCount", "Encoding", "Resolution", "RateControl", "Quality",
                        "H264", "Multicast", "SessionTimeout")) throw new IllegalArgumentException();
        int kbps = Integer.parseInt(value(rate, TYPES, "BitrateLimit"));
        if (kbps < 64 || kbps > 2048) throw new IllegalArgumentException();
        // Every non-writable setting supplied in a read/modify/write must still match the live profile.
        try {
            var expected = operation(parse(xml(envelope(encoder("tt:Configuration", p, second)))));
            unchanged(settings, expected);
        } catch (IOException | org.xml.sax.SAXException e) { throw new IllegalStateException(e); }
        provider.bitrate(p.token(), kbps);
    }

    private static void unchanged(Element given, Element expected) {
        var attrs = given.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            var a = attrs.item(i);
            if (!javax.xml.XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(a.getNamespaceURI())
                    && (!expected.hasAttribute(a.getNodeName()) || !expected.getAttribute(a.getNodeName()).equals(a.getNodeValue())))
                throw new IllegalArgumentException();
        }
        Set<String> seen = new HashSet<>();
        for (var n = given.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element e)) continue;
            var target = child(expected, TYPES, e.getLocalName());
            if (target == null || !TYPES.equals(e.getNamespaceURI()) || !seen.add(e.getLocalName())) throw new IllegalArgumentException();
            unchanged(e, target);
        }
        if (seen.isEmpty() && !tag(given, TYPES, "BitrateLimit")
                && !given.getTextContent().strip().equals(expected.getTextContent().strip())) throw new IllegalArgumentException();
    }

    private Reply image(Element op) {
        String source = value(op, IMAGING, "VideoSourceToken");
        if (!IMAGING.equals(op.getNamespaceURI()) || provider.profiles().stream().noneMatch(p -> p.source().equals(source)))
            return fault(400, "Invalid source");
        return switch (op.getLocalName()) {
            case "GetOptions" -> wrap("timg:GetOptions", "<timg:ImagingOptions>" + range("Brightness", 0, 100)
                + range("ColorSaturation", 0, 100) + range("Contrast", 0, 100) + "</timg:ImagingOptions>");
            case "GetImagingSettings" -> {
                var v = provider.image(source);
                yield wrap("timg:GetImagingSettings", "<timg:ImagingSettings>" + element("tt:Brightness", "" + v.brightness())
                    + element("tt:ColorSaturation", "" + v.saturation()) + element("tt:Contrast", "" + v.contrast()) + "</timg:ImagingSettings>");
            }
            case "SetImagingSettings" -> {
                Element s = child(op, IMAGING, "ImagingSettings");
                if (s == null || !NetworkService.only(s, "Brightness", "Contrast", "ColorSaturation")) yield fault(400, "Invalid settings");
                Integer b = setting(s, "Brightness"), c = setting(s, "Contrast"), sat = setting(s, "ColorSaturation");
                if (b == null && c == null && sat == null) yield fault(400, "Missing settings");
                provider.image(source, b, c, sat);
                yield wrap("timg:SetImagingSettings", "");
            }
            default -> fault(400, "Unsupported imaging operation");
        };
    }
    private static Integer setting(Element s, String name) {
        if (child(s, TYPES, name) == null) return null;
        int v = new java.math.BigDecimal(value(s, TYPES, name)).intValueExact();
        if (v < 0 || v > 100) throw new IllegalArgumentException();
        return v;
    }

    private synchronized String grant(String token) {
        long now = System.nanoTime();
        leases.values().removeIf(lease -> now - lease.expires >= 0);
        if (leases.size() >= 128) throw new IllegalStateException();
        String path = JPEG + UUID.randomUUID();
        leases.put(path, new Lease(token, now + 30_000_000_000L));
        return address + path;
    }

    void snapshot(HttpExchange exchange, String path) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!"GET".equals(exchange.getRequestMethod()) || exchange.getRequestURI().getRawQuery() != null) {
            exchange.sendResponseHeaders(405, -1);
            return;
        }
        Lease lease;
        synchronized (this) { lease = leases.remove(path); }
        if (lease == null || System.nanoTime() - lease.expires >= 0) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        byte[] data;
        Instant captured = Instant.now();
        try { data = provider.jpeg(lease.token); }
        catch (RuntimeException e) { exchange.sendResponseHeaders(503, -1); return; }
        exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
        exchange.getResponseHeaders().set("X-Captured-At", captured.toString());
        exchange.sendResponseHeaders(200, data.length);
        exchange.getResponseBody().write(data);
    }
}
