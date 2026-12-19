package io.github.lunasaw.onvif.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Isolated Media1 camera fixture. Video is supplied by caller-managed RTSP sources. */
public final class OnvifServer implements AutoCloseable {
    private static final String DEVICE_PATH = "/onvif/device_service";
    private static final String MEDIA_PATH = "/onvif/media_service";
    private static final String PTZ_PATH = "/onvif/ptz_service";
    private static final String GROUP = "239.255.255.250";
    private static final int MULTICAST_PORT = 3702;
    private static final Set<String> METHODS =
        Set.of("GetScopes", "GetNetworkInterfaces", "SetNetworkInterfaces", "SystemReboot", "GetProfile", "GetSnapshotUri",
            "GetVideoEncoderConfigurations", "GetVideoEncoderConfiguration", "GetVideoEncoderConfigurationOptions",
            "SetVideoEncoderConfiguration", "GetOptions", "GetImagingSettings", "SetImagingSettings", "GetDeviceInformation", "GetServices", "GetCapabilities", "GetSystemDateAndTime", "GetProfiles", "GetStreamUri",
            "GetServiceCapabilities", "GetConfigurations", "GetConfiguration", "GetConfigurationOptions", "GetNodes", "GetNode",
            "GetStatus", "AbsoluteMove", "RelativeMove", "ContinuousMove", "Stop", "GetPresets", "SetPreset", "GotoPreset",
            "RemovePreset", "GetEventProperties", "CreatePullPointSubscription", "PullMessages", "Renew", "Unsubscribe", "SetSynchronizationPoint",
            "GetRecordings", "GetRecordingConfiguration", "GetReplayUri", "FindRecordings",
            "GetRecordingSearchResults", "GetRecordingInformation", "GetSearchState", "EndSearch",
            "GetRecordingJobs", "GetRecordingJobConfiguration", "GetRecordingJobState", "SetRecordingJobMode");

    public record Config(String bind, int httpPort, int discoveryPort, URI mainRtsp, URI subRtsp,
                         String cameraName, String username, String password, boolean multicast, URI replayRtsp, Instant archiveStart, Instant archiveEnd, Path recordingDirectory) {
        public Config(String bind, int httpPort, int discoveryPort, URI mainRtsp, URI subRtsp,
                      String cameraName, String username, String password, boolean multicast, URI replayRtsp,
                      Instant archiveStart, Instant archiveEnd) {
            this(bind, httpPort, discoveryPort, mainRtsp, subRtsp, cameraName, username, password, multicast, replayRtsp,
                archiveStart, archiveEnd, null);
        }
        public Config(String bind, int httpPort, int discoveryPort, URI mainRtsp, URI subRtsp,
                      String cameraName, String username, String password, boolean multicast, URI replayRtsp) {
            this(bind, httpPort, discoveryPort, mainRtsp, subRtsp, cameraName, username, password, multicast, replayRtsp, null, null);
        }
        public Config(String bind, int httpPort, int discoveryPort, URI mainRtsp, URI subRtsp,
                      String cameraName, String username, String password, boolean multicast) {
            this(bind, httpPort, discoveryPort, mainRtsp, subRtsp, cameraName, username, password, multicast, null);
        }

        public Config {
            localAddress(bind);
            if (!validPort(httpPort) || !validPort(discoveryPort)) throw new IllegalArgumentException("Invalid listener port");
            source(mainRtsp, bind);
            source(subRtsp, bind);
            if (replayRtsp != null) source(replayRtsp, bind);
            if ((archiveStart == null) != (archiveEnd == null) || (archiveStart != null
                    && (replayRtsp == null || !archiveStart.isBefore(archiveEnd))))
                throw new IllegalArgumentException("Archive interval requires replay RTSP and an increasing UTC interval");
            if (recordingDirectory != null && (replayRtsp == null || archiveStart != null || username == null))
                throw new IllegalArgumentException("Managed archive requires authenticated lab, replay RTSP and no static interval");
            if (recordingDirectory != null) OnvifRecordingJob.validateDirectory(recordingDirectory);
            if (cameraName == null || cameraName.isBlank() || cameraName.length() > 80 || cameraName.chars().anyMatch(c -> c < 32))
                throw new IllegalArgumentException("Camera name must contain 1 to 80 printable characters");
            if ((username == null) != (password == null) || (username != null
                    && (username.isBlank() || password.isBlank() || username.length() > 128 || password.length() > 256)))
                throw new IllegalArgumentException("A bounded username and password must both be configured");
            if (multicast && (bind.startsWith("127.") || (discoveryPort != 0 && discoveryPort != MULTICAST_PORT)))
                throw new IllegalArgumentException("Multicast requires an isolated private interface and UDP 3702");
        }

        @Override public String toString() { return "ONVIF camera server configuration (credentials and source URLs redacted)"; }
    }

    /** Explicit device identity; the embedding application owns uniqueness and persistence. */
    public record Identity(UUID endpointId, String serialNumber) {
        public Identity {
            if (endpointId == null || (endpointId.getMostSignificantBits() == 0
                    && endpointId.getLeastSignificantBits() == 0)) {
                throw new IllegalArgumentException("A non-nil ONVIF endpoint UUID is required");
            }
            if (serialNumber == null || !serialNumber.matches("[A-Za-z0-9_.-]{1,128}")) {
                throw new IllegalArgumentException("ONVIF serial must contain 1 to 128 letters, digits, underscores, dots or hyphens");
            }
        }

        private static Identity random() {
            UUID id = UUID.randomUUID();
            return new Identity(id, id.toString().substring(24));
        }
    }

    private final Config config;
    private final Consumer<String> events;
    private final HttpServer http;
    private final DatagramSocket discovery;
    private final ThreadPoolExecutor workers;
    private final Thread listener;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Identity identity;
    private final String address;
    private final String pathPrefix;
    record SharedEndpoint(int httpPort, Consumer<OnvifServer> release) {}
    private final SharedEndpoint group;
    private final int groupDiscoveryPort;
    public record Extensions(PtzPort ptz, EventSource events, RecordingProvider recordings, MediaProvider media,
                             DeviceManagement device, URI publishedOrigin, List<String> scopes, boolean announce, boolean digest) {
        public static final Extensions DEFAULT = new Extensions(null, null, null, null, null, null, List.of(), false, false);
        public Extensions {
            scopes = List.copyOf(scopes);
            if (publishedOrigin != null && (!"http".equals(publishedOrigin.getScheme()) || publishedOrigin.getPort() < 1
                    || publishedOrigin.getPort() > 65535 || publishedOrigin.getRawUserInfo() != null || publishedOrigin.getHost() == null
                    || !publishedOrigin.getRawPath().isEmpty() || publishedOrigin.getRawQuery() != null || publishedOrigin.getRawFragment() != null))
                throw new IllegalArgumentException("Expected literal HTTP origin");
        }
    }

    private final Extensions extensions;
    private final String local;
    private final DiscoveryMetadata metadata;
    private final DigestAccess digest;
    private final OnvifMedia media;
    private final OnvifPtz ptz;
    private final OnvifEvents notification;
    private final OnvifReplay replay;
    private final Map<String, Long> nonces = new HashMap<>();

    OnvifServer(Config config, Identity identity, Consumer<String> events, SharedEndpoint group, int groupDiscoveryPort, Extensions extensions)
            throws IOException {
        this.config = config;
        this.identity = identity;
        this.events = events;
        this.group = group;
        this.groupDiscoveryPort = groupDiscoveryPort;
        this.pathPrefix = group == null ? "" : "/cameras/" + identity.endpointId();
        InetAddress ip = localAddress(config.bind());
        this.extensions = Objects.requireNonNull(extensions);
        if (extensions.announce && !config.multicast() || extensions.recordings != null
                && (config.replayRtsp() != null || config.recordingDirectory() != null))
            throw new IllegalArgumentException("Incompatible discovery or recording mode");
        if (extensions.publishedOrigin != null && (localAddress(extensions.publishedOrigin.getHost()).isLoopbackAddress()
                != ip.isLoopbackAddress() || !ip.isLoopbackAddress() && config.username() == null))
            throw new IllegalArgumentException("Publication outside configured network boundary");
        this.metadata = new DiscoveryMetadata(identity.endpointId(), extensions.scopes);
        this.digest = extensions.digest ? new DigestAccess(config, identity.endpointId()) : null;
        this.ptz = new OnvifPtz(extensions.ptz);
        this.http = group == null ? HttpServer.create(new InetSocketAddress(ip, config.httpPort()), 64) : null;
        this.local = "http://" + config.bind() + ":" + (group == null ? http.getAddress().getPort() : group.httpPort()) + pathPrefix;
        this.address = extensions.publishedOrigin == null ? local : extensions.publishedOrigin.toASCIIString() + pathPrefix;
        this.media = extensions.media == null ? null : new OnvifMedia(extensions.media, address, config.bind());
        try {
            this.notification = new OnvifEvents(address, extensions.events);
            try {
                this.replay = extensions.recordings != null
                    ? new OnvifReplay(extensions.recordings, address + DEVICE_PATH, config.username() != null)
                    : new OnvifReplay(config.replayRtsp(), address + DEVICE_PATH, config.archiveStart(),
                        config.archiveEnd(), config.recordingDirectory());
            } catch (RuntimeException failure) {
                notification.close();
                throw failure;
            }
        } catch (RuntimeException failure) {
            if (http != null) http.stop(0);
            throw failure;
        }
        if (group != null) {
            this.discovery = null;
            this.workers = null;
            this.listener = null;
            return;
        }
        try {
            this.discovery = openDiscovery(config, ip);
        } catch (IOException | RuntimeException ex) {
            notification.close();
            replay.close();
            http.stop(0);
            throw ex;
        }
        this.workers = new ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            task -> daemon(task, "onvif-lab-http"));
        http.setExecutor(workers);
        http.createContext(DEVICE_PATH, this::handle);
        if (media != null) {
            http.createContext(OnvifMedia.SECOND, this::handle);
            http.createContext(OnvifMedia.IMAGE, this::handle);
            http.createContext(OnvifMedia.JPEG, this::handle);
        }
        http.createContext(MEDIA_PATH, this::handle);
        http.createContext(PTZ_PATH, this::handle);
        http.createContext(OnvifEvents.PATH, this::handle);
        if (replay.enabled()) {
            http.createContext(OnvifReplay.RECORDING_PATH, this::handle);
            http.createContext(OnvifReplay.REPLAY_PATH, this::handle);
        }
        if (replay.searchEnabled()) http.createContext(OnvifRecordingSearch.PATH, this::handle);
        listener = daemon(this::listen, "onvif-lab-discovery");
    }

    public static OnvifServer start(Config config, Consumer<String> events) throws IOException {
        return start(config, Identity.random(), events);
    }

    /** Starts a device whose endpoint UUID and serial survive listener restarts. */
    public static OnvifServer start(Config config, Identity identity, Consumer<String> events) throws IOException {
        return start(config, identity, events, Extensions.DEFAULT);
    }

    public static OnvifServer start(Config config, Identity identity, Consumer<String> events, Extensions extensions) throws IOException {
        OnvifServer server = new OnvifServer(Objects.requireNonNull(config), Objects.requireNonNull(identity),
            Objects.requireNonNull(events), null, 0, extensions);
        try {
            server.http.start();
            server.listener.start();
            server.announce(true);
            return server;
        } catch (RuntimeException ex) {
            server.close();
            throw ex;
        }
    }

    public URI localEndpoint() { return URI.create(local + DEVICE_PATH); }
    public int subscriptionCount() { return notification.subscriptionCount(); }
    public long droppedCount() { return notification.droppedCount(); }
    public void updateScopes(List<String> scopes) {
        if (closed.get()) throw new IllegalStateException("Closed");
        if (metadata.update(scopes)) announce(true);
    }

    private void announce(boolean hello) {
        if (!extensions.announce) return;
        byte[] notice = metadata.notice(hello, endpoint());
        try {
            discovery.send(new DatagramPacket(notice, notice.length, InetAddress.getByName(GROUP), MULTICAST_PORT));
        } catch (IOException e) {
            emit("{\"event\":\"error\",\"operation\":\"announcement\"}");
        }
    }

    public URI endpoint() { return URI.create(address + DEVICE_PATH); }
    public String discoveryHost() { return config.multicast() ? GROUP : config.bind(); }
    public int discoveryPort() { return group == null ? discovery.getLocalPort() : groupDiscoveryPort; }

    String groupContext() { return pathPrefix + "/"; }

    private static DatagramSocket openDiscovery(Config config, InetAddress ip) throws IOException {
        if (!config.multicast()) return new DatagramSocket(new InetSocketAddress(ip, config.discoveryPort()));
        var network = NetworkInterface.getByInetAddress(ip);
        if (network == null || !network.isUp()) throw new SocketException("Explicit multicast interface unavailable");
        var socket = new MulticastSocket(null);
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByName(GROUP), MULTICAST_PORT));
            socket.setNetworkInterface(network);
            socket.setTimeToLive(1);
            socket.joinGroup(new InetSocketAddress(GROUP, MULTICAST_PORT), network);
            return socket;
        } catch (IOException | RuntimeException ex) {
            socket.close();
            throw ex;
        }
    }

    void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String rawPath = exchange.getRequestURI().getRawPath();
            if (closed.get() || !rawPath.startsWith(pathPrefix + "/")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            String path = rawPath.substring(pathPrefix.length());
            if (media != null && path.startsWith(OnvifMedia.JPEG)) {
                media.snapshot(exchange, path);
                return;
            }
            if (!(media != null && (OnvifMedia.SECOND.equals(path) || OnvifMedia.IMAGE.equals(path)) || DEVICE_PATH.equals(path) || MEDIA_PATH.equals(path) || PTZ_PATH.equals(path) || OnvifEvents.acceptsPath(path) || replay.acceptsPath(path))) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String operationName = "Invalid";
            Reply reply;
            try {
                byte[] request = exchange.getRequestBody().readNBytes(MAX_XML + 1);
                if (request.length > MAX_XML) {
                    reply = fault(413, "Request too large");
                } else {
                    Element root = parse(request);
                    Element op = operation(root);
                    if (op == null) {
                        reply = fault(400, "Invalid SOAP envelope");
                    } else {
                        operationName = METHODS.contains(op.getLocalName()) ? op.getLocalName() : "Unsupported";
                        boolean readableClock = DEVICE_PATH.equals(path) && tag(op, DEVICE, "GetSystemDateAndTime");
                        reply = readableClock || (digest == null ? authentic(root) : digest.authorize(exchange)) ? dispatch(path, op) : fault(401, "NotAuthorized");
                    }
                }
            } catch (IllegalArgumentException | ArithmeticException ex) {
                reply = fault(400, "Invalid argument");
            } catch (RuntimeException ex) {
                reply = fault(500, "Device unavailable");
            } catch (IOException | SAXException ex) {
                reply = fault(400, "Invalid SOAP request");
            }
            emit("{\"event\":\"soap\",\"operation\":" + json(operationName) + ",\"success\":" + (reply.status() == 200)
                + ",\"status\":" + reply.status() + "}");
            byte[] payload = xml(envelope(reply.body()));
            exchange.getResponseHeaders().set("Content-Type", "application/soap+xml; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(reply.status(), payload.length);
            exchange.getResponseBody().write(payload);
            if (reply.status() == 200 && "SystemReboot".equals(operationName) && DEVICE_PATH.equals(path)) {
                exchange.getResponseBody().close();
                extensions.device.reboot();
            }
        }
    }

    private Reply dispatch(String path, Element op) {
        if (media != null && (MEDIA_PATH.equals(path) || OnvifMedia.SECOND.equals(path) || OnvifMedia.IMAGE.equals(path)))
            return media.dispatch(path, op);
        if (PTZ_PATH.equals(path)) return ptz.dispatch(op);
        if (OnvifEvents.acceptsPath(path)) return notification.dispatch(path, op);
        if (replay.acceptsPath(path)) return replay.dispatch(path, op);
        if (DEVICE_PATH.equals(path)) {
            if (tag(op, DEVICE, "GetSystemDateAndTime")) return success(systemDateAndTime());
            if (tag(op, DEVICE, "GetDeviceInformation")) return success(
                "<tds:GetDeviceInformationResponse>" + element("tds:Manufacturer", "Voglander Lab")
                    + element("tds:Model", config.cameraName()) + element("tds:FirmwareVersion", "1.0")
                    + element("tds:SerialNumber", identity.serialNumber())
                    + element("tds:HardwareId", "ONVIF-MEDIA1-LAB") + "</tds:GetDeviceInformationResponse>");
            if (tag(op, DEVICE, "GetServices")) return success(
                "<tds:GetServicesResponse>" + service(DEVICE, DEVICE_PATH) + service(MEDIA, MEDIA_PATH) + service(PTZ, PTZ_PATH)
                    + (media == null ? "" : service(MEDIA2, OnvifMedia.SECOND) + service(IMAGING, OnvifMedia.IMAGE))
                    + service(EVENTS, OnvifEvents.PATH) + (replay.enabled()
                        ? service(RECORDING, OnvifReplay.RECORDING_PATH) + service(REPLAY, OnvifReplay.REPLAY_PATH) : "")
                    + (replay.searchEnabled() ? service(SEARCH, OnvifRecordingSearch.PATH) : "")
                    + "</tds:GetServicesResponse>");
            if (tag(op, DEVICE, "GetCapabilities")) return success(capabilities(op));
            if (tag(op, DEVICE, "GetScopes")) return metadata.read();
            if (extensions.device != null) return NetworkService.dispatch(extensions.device, op);
        }
        if (MEDIA_PATH.equals(path)) {
            if (tag(op, MEDIA, "GetProfiles")) return success("<trt:GetProfilesResponse>"
                + profile("main", "Main", 640, 360, 15) + profile("sub", "Sub", 320, 180, 10) + "</trt:GetProfilesResponse>");
            if (tag(op, MEDIA, "GetStreamUri")) {
                URI uri = switch (value(op, MEDIA, "ProfileToken")) {
                    case "main" -> config.mainRtsp();
                    case "sub" -> config.subRtsp();
                    default -> null;
                };
                if (uri == null) return fault(400, "Unknown profile");
                return success("<trt:GetStreamUriResponse><trt:MediaUri>" + element("tt:Uri", uri.toASCIIString())
                    + "<tt:InvalidAfterConnect>false</tt:InvalidAfterConnect><tt:InvalidAfterReboot>false</tt:InvalidAfterReboot>"
                    + "<tt:Timeout>PT60S</tt:Timeout></trt:MediaUri></trt:GetStreamUriResponse>");
            }
        }
        return fault(400, "Operation not supported by this lab");
    }

    private String capabilities(Element op) {
        String category = value(op, DEVICE, "Category");
        boolean all = category.isBlank() || "All".equals(category);
        StringBuilder body = new StringBuilder("<tds:GetCapabilitiesResponse><tds:Capabilities>");
        if (all || "Device".equals(category)) {
            body.append("<tt:Device>").append(element("tt:XAddr", address + DEVICE_PATH)).append("</tt:Device>");
        }
        if (all || "Events".equals(category)) {
            body.append("<tt:Events>").append(element("tt:XAddr", address + OnvifEvents.PATH))
                .append("<tt:WSSubscriptionPolicySupport>false</tt:WSSubscriptionPolicySupport>"
                    + "<tt:WSPullPointSupport>true</tt:WSPullPointSupport><tt:WSPausableSubscriptionManagerInterfaceSupport>false"
                    + "</tt:WSPausableSubscriptionManagerInterfaceSupport></tt:Events>");
        }
        if (media != null && (all || "Imaging".equals(category)))
            body.append("<tt:Imaging>").append(element("tt:XAddr", address + OnvifMedia.IMAGE)).append("</tt:Imaging>");
        if (all || "Media".equals(category)) {
            body.append("<tt:Media>").append(element("tt:XAddr", address + MEDIA_PATH)).append("</tt:Media>");
        }
        if (all || "PTZ".equals(category)) {
            body.append("<tt:PTZ>").append(element("tt:XAddr", address + PTZ_PATH)).append("</tt:PTZ>");
        }
        if (all && replay.enabled()) {
            body.append("<tt:Extension><tt:Recording>").append(element("tt:XAddr", address + OnvifReplay.RECORDING_PATH))
                .append("<tt:ReceiverSource>false</tt:ReceiverSource><tt:MediaProfileSource>false</tt:MediaProfileSource>"
                    + "<tt:DynamicRecordings>false</tt:DynamicRecordings><tt:DynamicTracks>false</tt:DynamicTracks>"
                    + "<tt:MaxStringLength>128</tt:MaxStringLength></tt:Recording>");
            if (replay.searchEnabled()) body.append("<tt:Search>")
                .append(element("tt:XAddr", address + OnvifRecordingSearch.PATH))
                .append("<tt:MetadataSearch>false</tt:MetadataSearch></tt:Search>");
            body.append("<tt:Replay>")
                .append(element("tt:XAddr", address + OnvifReplay.REPLAY_PATH)).append("</tt:Replay></tt:Extension>");
        }
        return body.append("</tds:Capabilities></tds:GetCapabilitiesResponse>").toString();
    }

    private static String systemDateAndTime() {
        var now = Instant.now().atOffset(ZoneOffset.UTC);
        return "<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime>"
            + "<tt:DateTimeType>Manual</tt:DateTimeType><tt:DaylightSavings>false</tt:DaylightSavings>"
            + "<tt:TimeZone><tt:TZ>UTC0</tt:TZ></tt:TimeZone><tt:UTCDateTime><tt:Time>"
            + element("tt:Hour", Integer.toString(now.getHour())) + element("tt:Minute", Integer.toString(now.getMinute()))
            + element("tt:Second", Integer.toString(now.getSecond())) + "</tt:Time><tt:Date>"
            + element("tt:Year", Integer.toString(now.getYear())) + element("tt:Month", Integer.toString(now.getMonthValue()))
            + element("tt:Day", Integer.toString(now.getDayOfMonth()))
            + "</tt:Date></tt:UTCDateTime></tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>";
    }

    private String service(String namespace, String path) {
        return "<tds:Service>" + element("tds:Namespace", namespace) + element("tds:XAddr", address + path)
            + "<tds:Version><tt:Major>2</tt:Major><tt:Minor>0</tt:Minor></tds:Version></tds:Service>";
    }

    private String profile(String token, String name, int width, int height, int fps) {
        return "<trt:Profiles token=\"" + token + "\" fixed=\"true\">" + element("tt:Name", name)
            + "<tt:VideoEncoderConfiguration token=\"encoder-" + token + "\">"
            + element("tt:Name", name + " H.264") + "<tt:UseCount>1</tt:UseCount><tt:Encoding>H264</tt:Encoding>"
            + "<tt:Resolution><tt:Width>" + width + "</tt:Width><tt:Height>" + height + "</tt:Height></tt:Resolution>"
            + "<tt:Quality>5</tt:Quality><tt:RateControl><tt:FrameRateLimit>" + fps + "</tt:FrameRateLimit>"
            + "<tt:EncodingInterval>1</tt:EncodingInterval><tt:BitrateLimit>768</tt:BitrateLimit></tt:RateControl>"
            + "<tt:H264><tt:GovLength>" + fps + "</tt:GovLength><tt:H264Profile>Main</tt:H264Profile></tt:H264>"
            + "<tt:Multicast><tt:Address><tt:Type>IPv4</tt:Type><tt:IPv4Address>0.0.0.0</tt:IPv4Address></tt:Address>"
            + "<tt:Port>0</tt:Port><tt:TTL>1</tt:TTL><tt:AutoStart>false</tt:AutoStart></tt:Multicast>"
            + "<tt:SessionTimeout>PT60S</tt:SessionTimeout></tt:VideoEncoderConfiguration>"
            + OnvifPtz.configuration("tt:PTZConfiguration", extensions.ptz == null ? "" : extensions.ptz.head(token)) + "</trt:Profiles>";
    }

    private boolean authentic(Element root) {
        if (config.username() == null) return true;
        var token = child(child(child(root, S, "Header"), WSSE, "Security"), WSSE, "UsernameToken");
        if (!equal(value(token, WSSE, "Username"), config.username())) return false;
        Element password = child(token, WSSE, "Password");
        if (password == null || !DIGEST.equals(password.getAttribute("Type"))) return false;
        String created = value(token, WSU, "Created");
        String encoded = value(token, WSSE, "Nonce");
        if (encoded.length() > 120) return false;
        try {
            byte[] nonce = Base64.getDecoder().decode(encoded);
            Instant now = Instant.now(), stamp = Instant.parse(created);
            if (nonce.length < 12 || nonce.length > 64 || stamp.isBefore(now.minusSeconds(120)) || stamp.isAfter(now.plusSeconds(120))
                    || !equal(password.getTextContent(), passwordDigest(nonce, created, config.password()))) return false;
            String canonicalNonce = Base64.getEncoder().encodeToString(nonce);
            synchronized (nonces) {
                long current = System.nanoTime();
                nonces.entrySet().removeIf(entry -> current - entry.getValue() >= 0);
                if (nonces.size() >= 2048 || nonces.containsKey(canonicalNonce)) return false;
                nonces.put(canonicalNonce, current + Duration.ofMinutes(4).toNanos());
                return true;
            }
        } catch (IllegalArgumentException | DateTimeParseException ex) {
            return false;
        }
    }

    private void listen() {
        byte[] buffer = new byte[8193];
        while (!closed.get()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                discovery.receive(packet);
                if (packet.getLength() > 8192 || !(packet.getAddress() instanceof Inet4Address)) continue;
                localAddress(packet.getAddress().getHostAddress());
                byte[] reply = probe(Arrays.copyOf(buffer, packet.getLength()));
                if (reply == null) continue;
                discovery.send(new DatagramPacket(reply, reply.length, packet.getSocketAddress()));
                emit("{\"event\":\"discovery\",\"operation\":\"ProbeMatches\",\"success\":true}");
            } catch (SocketException ex) {
                if (!closed.get()) emit("{\"event\":\"error\",\"operation\":\"DiscoveryListener\",\"success\":false}");
                return;
            } catch (IOException | SAXException | IllegalArgumentException ignored) {
                // Invalid probes are intentionally ignored, including off-boundary source addresses.
            }
        }
    }

    byte[] groupProbe(byte[] payload) throws IOException, SAXException {
        return closed.get() ? null : probe(payload);
    }

    void groupProbeSent() {
        emit("{\"event\":\"discovery\",\"operation\":\"ProbeMatches\",\"success\":true}");
    }

    private byte[] probe(byte[] payload) throws IOException, SAXException {
        return metadata.reply(parse(payload), endpoint());
    }

    private static boolean validPort(int port) { return port >= 0 && port <= 65535; }

    static InetAddress localAddress(String address) {
        if (address == null || !address.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}"))
            throw new IllegalArgumentException("Use literal loopback or explicitly isolated private IPv4");
        String[] parts = address.split("\\.");
        byte[] result = new byte[4];
        int[] values = new int[4];
        for (int i = 0; i < parts.length; i++) {
            values[i] = Integer.parseInt(parts[i]);
            if (values[i] > 255) throw new IllegalArgumentException("Invalid platform IP address");
            result[i] = (byte) values[i];
        }
        if (!(values[0] == 127 || values[0] == 10 || (values[0] == 172 && values[1] >= 16 && values[1] <= 31)
                || (values[0] == 192 && values[1] == 168))) throw new IllegalArgumentException("Use loopback or explicitly isolated private IPv4");
        try {
            return InetAddress.getByAddress(result);
        } catch (java.net.UnknownHostException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static void source(URI source, String bind) {
        if (source == null || !"rtsp".equals(source.getScheme()) || !bind.equals(source.getHost())
                || source.getRawUserInfo() != null || source.getRawFragment() != null
                || source.getPort() == 0 || source.getPort() > 65535 || source.getRawPath() == null || source.getRawPath().isBlank()
                || source.toASCIIString().length() > 1024) {
            throw new IllegalArgumentException("RTSP source must use the camera's literal IP and a non-empty path with no user info");
        }
    }

    private static Thread daemon(Runnable action, String name) {
        var thread = new Thread(action, name);
        thread.setDaemon(true);
        return thread;
    }

    private synchronized void emit(String event) {
        events.accept(event);
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (group == null) {
            announce(false);
            discovery.close();
            http.stop(0);
            workers.shutdownNow();
        } else {
            group.release.accept(this);
        }
        notification.close();
        replay.close();
        synchronized (nonces) {
            nonces.clear();
        }
        if (listener != null) {
            try { listener.join(1000); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        }
    }

}
