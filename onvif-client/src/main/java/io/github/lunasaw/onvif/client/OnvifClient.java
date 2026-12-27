package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.w3c.dom.Element;

/** Small, dependency-free Media1 Client. Reuse one instance to reuse HTTP connections. */
public final class OnvifClient {
    private static final String SOAP = "http://www.w3.org/2003/05/soap-envelope";
    private static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl";
    private static final String MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    private static final String TYPES = "http://www.onvif.org/ver10/schema";
    private static final String WSSEC = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int RESPONSE_LIMIT = 256 * 1024;

    public record DeviceInfo(String manufacturer, String model, String firmware, String serial, String hardware) {}
    public record Profile(String token, String name, String codec, String width, String height, String fps) {}
    public record Credentials(String username, String password) {
        public Credentials {
            Objects.requireNonNull(username);
            Objects.requireNonNull(password);
            if (username.isBlank() || username.length() > 128 || password.length() > 256) {
                throw new IllegalArgumentException("Invalid credential length");
            }
        }
        @Override public String toString() { return "Credentials[redacted]"; }
    }

    public static final class OnvifException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int status;
        public OnvifException(int status, String reason) {
            super(reason);
            this.status = status;
        }
        public int status() { return status; }
    }

    /** The bounded body subscriber cancelled the response before returning any partial XML. */
    public static final class ResponseTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;
        ResponseTooLargeException() { super("ONVIF response exceeds size limit"); }
    }

    /** Internal SOAP exchange boundary. The client owns deadlines and cancellation for all peers. */
    @FunctionalInterface
    interface SoapExchange {
        CompletableFuture<SoapReply> submit(URI uri, String action, String envelope, String authorization);
    }

    record SoapReply(int status, byte[] body, String challenge) {
        @Override public String toString() { return "SoapReply[status=" + status + "]"; }
    }

    private final SoapExchange exchange;
    private final Duration timeout;

    public OnvifClient() { this(Duration.ofSeconds(4)); }

    private final boolean digest;

    public OnvifClient(Duration timeout) { this(timeout, false); }

    /** Explicit HTTP Digest mode. No WS-Security credentials are emitted in this mode. */
    public OnvifClient(Duration timeout, boolean digest) {
        this(timeout, digest, null);
    }

    OnvifClient(Duration timeout, boolean digest, SoapExchange exchange) {
        this.digest = digest;
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Timeout must be positive and no more than 30 seconds");
        }
        this.timeout = timeout;
        this.exchange = exchange == null ? httpExchange(timeout) : exchange;
    }

    private static SoapExchange httpExchange(Duration timeout) {
        HttpClient http = HttpClient.newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
        return (uri, action, envelope, authorization) -> {
            var request = HttpRequest.newBuilder(uri).timeout(timeout)
                .header("Content-Type", "application/soap+xml; charset=utf-8; action=\"" + action + "\"")
                .POST(HttpRequest.BodyPublishers.ofString(envelope, StandardCharsets.UTF_8));
            if (authorization != null) request.header("Authorization", authorization);
            var pending = http.sendAsync(request.build(), ignored -> new BoundedBody(RESPONSE_LIMIT));
            var reply = pending.thenApply(response -> new SoapReply(response.statusCode(), response.body(),
                response.headers().firstValue("WWW-Authenticate").orElse("")));
            // Cancelling a dependent stage need not cancel its source. Explicitly release the original request.
            reply.whenComplete((result, error) -> {
                if (reply.isCancelled()) pending.cancel(true);
            });
            return reply;
        };
    }

    public DeviceInfo deviceInformation(URI device, Credentials credentials) throws IOException, InterruptedException {
        var info = call(controlEndpoint(device), DEVICE, "GetDeviceInformation", "", credentials);
        return new DeviceInfo(Xml.text(info,"Manufacturer"), Xml.text(info,"Model"), Xml.text(info,"FirmwareVersion"),
            Xml.text(info,"SerialNumber"), Xml.text(info,"HardwareId"));
    }

    /** Optional capability lookup; never performed implicitly by the request path. */
    public Optional<URI> mediaCapability(URI device, Credentials credentials) throws IOException, InterruptedException {
        var response = call(controlEndpoint(device), DEVICE, "GetCapabilities", "<m:Category>Media</m:Category>", credentials);
        String address = Xml.text(Xml.first(response, TYPES, "Media"), "XAddr");
        if (address.isBlank()) return Optional.empty();
        return Optional.of(vettedMediaEndpoint(device, address));
    }

    public Map<String, URI> services(URI device, Credentials credentials) throws IOException, InterruptedException {
        return readServices(device, credentials, null);
    }

    public URI mediaService(URI device, Credentials credentials) throws IOException, InterruptedException {
        URI result = readServices(device, credentials, MEDIA).get(MEDIA);
        if (result == null) throw new OnvifException(200, "Device did not advertise a Media1 service");
        return result;
    }

    private Map<String, URI> readServices(URI device, Credentials credentials, String only)
            throws IOException, InterruptedException {
        var response = call(device, DEVICE, "GetServices", "<m:IncludeCapability>false</m:IncludeCapability>", credentials);
        var result = new LinkedHashMap<String, URI>();
        for (var service : Xml.elements(response, DEVICE, "Service", 64)) {
            String namespace = Xml.text(service, "Namespace");
            if (namespace.isBlank() || (only != null && !only.equals(namespace))) continue;
            String address = Xml.text(service, "XAddr");
            if (!address.isBlank()) result.putIfAbsent(namespace, vettedMediaEndpoint(device, address));
        }
        return Map.copyOf(result);
    }

    public String deviceUtcTime(URI device) throws IOException, InterruptedException {
        var response = call(device, DEVICE, "GetSystemDateAndTime", "", null);
        var utc = Xml.first(response, TYPES, "UTCDateTime");
        if (utc == null) throw new OnvifException(200, "Camera did not return its UTC clock");
        return "%04d-%02d-%02dT%02d:%02d:%02dZ".formatted(
            integer(utc, "Year"), integer(utc,"Month"), integer(utc,"Day"),
            integer(utc,"Hour"), integer(utc,"Minute"), integer(utc,"Second"));
    }

    private static int integer(Element root, String field) throws OnvifException {
        try { return Integer.parseInt(Xml.text(root,field)); }
        catch (NumberFormatException ex) { throw new OnvifException(200, "Camera passed an invalid UTC clock"); }
    }

    public List<Profile> profiles(URI media, Credentials credentials) throws IOException, InterruptedException {
        var response = call(controlEndpoint(media), MEDIA, "GetProfiles", "", credentials);
        var result = new ArrayList<Profile>();
        for (var entry : Xml.elements(response, MEDIA, "Profiles", 64)) {
            String token = entry.getAttribute("token");
            if (token.isBlank() || token.length() > 256) continue;
            var encoder = Xml.first(entry, TYPES,"VideoEncoderConfiguration");
            result.add(new Profile(token, Xml.text(entry,"Name"), Xml.text(encoder,"Encoding"),
                Xml.text(encoder,"Width"), Xml.text(encoder,"Height"), Xml.text(encoder,"FrameRateLimit")));
        }
        return List.copyOf(result);
    }

    /** One HTTP request when the caller already has the Media1 endpoint and profile token. */
    public URI streamUri(URI media, String token, Credentials credentials) throws IOException, InterruptedException {
        if (token == null || token.isBlank() || token.length() > 256) throw new IllegalArgumentException("Choose a valid profile token");
        var response = call(controlEndpoint(media), MEDIA, "GetStreamUri",
            "<m:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol>"
                + "</tt:Transport></m:StreamSetup><m:ProfileToken>" + Xml.escape(token) + "</m:ProfileToken>", credentials);
        return vettedRtsp(media,Xml.text(response,"Uri"));
    }

    static URI vettedRtsp(URI origin, String raw) throws OnvifException {
        URI result = parseUri(raw, "Device returned an invalid RTSP URI");
        if (!"rtsp".equalsIgnoreCase(result.getScheme()) || result.getRawUserInfo() != null || result.getRawFragment() != null
            || result.getPort() == 0 || result.getPort() > 65535) {
            throw new OnvifException(200, "Device did not return an acceptable RTSP URI");
        }
        sameDevice(origin, result);
        return result;
    }

    /** Reuse the endpoint and tokens from initial inspection, instead of re-running GetServices on every request. */
    public CameraSession open(URI device, Credentials credentials) throws IOException, InterruptedException {
        URI endpoint = mediaService(device, credentials);
        return new CameraSession(this, endpoint, profiles(endpoint, credentials));
    }

    public record CameraSession(OnvifClient client, URI mediaEndpoint, List<Profile> profiles) {
        public CameraSession { profiles = List.copyOf(profiles); }
        public URI resolve(String profileToken, Credentials credentials) throws IOException, InterruptedException {
            if (profiles.stream().noneMatch(p -> p.token.equals(profileToken))) throw new IllegalArgumentException("Unknown camera profile");
            return client.streamUri(mediaEndpoint, profileToken, credentials);
        }
    }

    Element call(URI uri, String ns, String operation, String payload, Credentials credentials)
            throws IOException, InterruptedException {
        return call(uri, ns, operation, payload, "", ns + "/" + operation, credentials);
    }

    Element call(URI uri, String ns, String operation, String payload, String addressing, String action, Credentials credentials)
            throws IOException, InterruptedException {
        String body = "<s:Envelope xmlns:s=\"" + SOAP + "\" xmlns:m=\"" + ns
            + "\" xmlns:tt=\"" + TYPES + "\">" + security(digest ? null : credentials, addressing)
            + "<s:Body><m:" + operation + ">" + payload + "</m:" + operation + "></s:Body></s:Envelope>";
        URI endpoint = controlEndpoint(uri);
        var response = send(exchange.submit(endpoint, action, body, null));
        if (digest && credentials != null && response.status() == 401) {
            String header = DigestHeader.create(response.challenge(), credentials, endpoint);
            response = send(exchange.submit(endpoint, action, body, header));
        }
        int status = response.status();
        if (status == 401 || status == 403) throw new OnvifException(status, "Camera authentication denied");
        if (status >= 300 && status < 400) throw new OnvifException(status, "ONVIF redirects are disabled");
        if (status != 200 && status != 400 && status != 500) throw new OnvifException(status, "Camera HTTP request failed");
        Element root = Xml.parse(response.body());
        Element soapBody = Xml.first(root, SOAP, "Body");
        Element fault = Xml.first(soapBody,SOAP,"Fault");
        if (fault != null || status != 200) {
            boolean denied = fault != null && (fault.getTextContent().contains("NotAuthorized") || fault.getTextContent().contains("FailedAuthentication"));
            throw new OnvifException(status, denied ? "Camera authentication denied" : "Camera reported a SOAP fault for " + operation);
        }
        var reply = Xml.first(soapBody, ns, operation + "Response");
        if (reply == null) throw new OnvifException(status, "Unexpected SOAP response for " + operation);
        return reply;
    }

    static URI vettedMediaEndpoint(URI device, String address) throws OnvifException {
        URI result = parseUri(address, "Device returned an invalid Media1 address");
        controlEndpoint(result);
        sameDevice(device, result);
        if ("https".equalsIgnoreCase(device.getScheme()) && !"https".equalsIgnoreCase(result.getScheme())) {
            throw new OnvifException(200, "Camera attempted to downgrade its HTTPS Media1 service");
        }
        return result;
    }

    private static URI controlEndpoint(URI value) {
        Objects.requireNonNull(value);
        if (!("http".equalsIgnoreCase(value.getScheme()) || "https".equalsIgnoreCase(value.getScheme()))
            || value.getHost() == null || value.getRawUserInfo() != null || value.getRawFragment() != null
            || value.getPort() == 0 || value.getPort() > 65535) throw new IllegalArgumentException("Expected an HTTP(S) camera endpoint");
        return value;
    }

    private static void sameDevice(URI origin, URI target) throws OnvifException {
        if (target.getHost() == null || !target.getHost().equalsIgnoreCase(origin.getHost())) {
            throw new OnvifException(200, "Device advertised a different host; cross-host requests are disabled");
        }
    }

    private static URI parseUri(String value, String error) throws OnvifException {
        try { return URI.create(value); }
        catch (IllegalArgumentException ex) { throw new OnvifException(200, error); }
    }

    private SoapReply send(CompletableFuture<SoapReply> future) throws IOException, InterruptedException {
        try {
            return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            throw new java.net.http.HttpTimeoutException("ONVIF HTTP deadline exceeded");
        } catch (InterruptedException error) {
            future.cancel(true);
            throw error;
        } catch (ExecutionException error) {
            if (error.getCause() instanceof IOException ioe) throw ioe;
            throw new IOException("ONVIF HTTP request failed", error.getCause());
        }
    }

    private static String security(Credentials auth, String addressing) {
        if (auth == null) return addressing.isEmpty() ? "" : "<s:Header>" + addressing + "</s:Header>";
        byte[] nonce = new byte[20];
        RANDOM.nextBytes(nonce);
        String created = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        final byte[] digest;
        try {
            // SHA-1 is the WS-Security UsernameToken wire format, not a password storage scheme.
            var sha = MessageDigest.getInstance("SHA-1");
            sha.update(nonce);
            sha.update(created.getBytes(StandardCharsets.UTF_8));
            digest = sha.digest(auth.password.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        var b64 = Base64.getEncoder();
        return "<s:Header>" + addressing + "<wsse:Security xmlns:wsse=\"" + WSSEC + "wssecurity-secext-1.0.xsd\""
            + " xmlns:wsu=\"" + WSSEC + "wssecurity-utility-1.0.xsd\"><wsse:UsernameToken><wsse:Username>"
            + Xml.escape(auth.username) + "</wsse:Username><wsse:Password Type=\"" + WSSEC
            + "username-token-profile-1.0#PasswordDigest\">" + b64.encodeToString(digest)
            + "</wsse:Password><wsse:Nonce EncodingType=\"" + WSSEC + "soap-message-security-1.0#Base64Binary\">"
            + b64.encodeToString(nonce) + "</wsse:Nonce><wsu:Created>" + created
            + "</wsu:Created></wsse:UsernameToken></wsse:Security></s:Header>";
    }
}
