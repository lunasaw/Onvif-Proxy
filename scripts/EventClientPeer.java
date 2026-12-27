package io.github.lunasaw.onvif.client;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** Bridge the real client encoder/decoder to an in-process SOAP service, without opening a socket. */
public final class EventClientPeer {
    private EventClientPeer() {}

    public record Reply(int status, byte[] body, String challenge) {
        public Reply(int status, byte[] body) { this(status, body, ""); }
    }

    @FunctionalInterface
    public interface Service {
        Reply dispatch(URI destination, byte[] envelope, String authorization) throws Exception;
    }

    public static EventClient connect(URI endpoint, boolean digest, Service peer) {
        var client = new OnvifClient(Duration.ofSeconds(4), digest, (uri, action, xml, auth) -> {
            try {
                var reply = peer.dispatch(uri, xml.getBytes(StandardCharsets.UTF_8), auth);
                return CompletableFuture.completedFuture(new OnvifClient.SoapReply(reply.status(), reply.body(), reply.challenge()));
            } catch (Exception failure) {
                return CompletableFuture.failedFuture(failure);
            }
        });
        return new EventClient(client, endpoint);
    }
}
