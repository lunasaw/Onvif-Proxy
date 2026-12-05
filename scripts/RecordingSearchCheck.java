import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.RecordingClient;
import java.net.URI;
import java.time.Instant;

public final class RecordingSearchCheck {
    public static void main(String[] args) throws Exception {
        var device = URI.create(args[0]);
        var auth = new OnvifClient.Credentials(System.getenv("ONVIF_USERNAME"), System.getenv("ONVIF_PASSWORD"));
        var transport = new OnvifClient();
        var services = transport.services(device, auth);
        var search = services.get(RecordingClient.SEARCH_SERVICE);
        var from = Instant.parse(args[1]);
        var to = Instant.parse(args[2]);
        if (search == null) throw new AssertionError("Search service missing for configured archive");
        var client = new RecordingClient(transport, services.get(RecordingClient.RECORDING_SERVICE),
            services.get(RecordingClient.REPLAY_SERVICE));
        var found = client.search(search, from.plusMillis(1), to.minusMillis(1), auth);
        if (found.size() != 1 || !found.get(0).earliest().equals(from) || !found.get(0).latest().equals(to)
                || !"Stopped".equals(found.get(0).status())) {
            throw new AssertionError("Expected exact device archive coverage");
        }
        if (!client.search(search, from.minusSeconds(10), from, auth).isEmpty()
                || !client.search(search, to, to.plusSeconds(10), auth).isEmpty()) {
            throw new AssertionError("Endpoint-touching windows do not overlap");
        }
        if (client.search(search, from.minusSeconds(1), from.plusMillis(1), auth).size() != 1
                || client.search(search, to.minusMillis(1), to.plusSeconds(1), auth).size() != 1) {
            throw new AssertionError("Partially overlapping windows did not return the archive");
        }
        try {
            client.search(search, from, from, auth);
            throw new AssertionError("Zero-length window accepted");
        } catch (IllegalArgumentException expected) {}
        for (int i = 0; i < 34; i++) {
            if (client.search(search, from, to, auth).size() != 1)
                throw new AssertionError("A completed search must release its bounded session");
        }
        System.out.println(client.replayUri(found.get(0).token(), auth));
    }
}
