import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.RecordingClient;
import java.net.URI;

public final class ReplayCheck {
    public static void main(String[] args) throws Exception {
        var device = URI.create(args[0]);
        var auth = new OnvifClient.Credentials(System.getenv("ONVIF_USERNAME"), System.getenv("ONVIF_PASSWORD"));
        var client = new OnvifClient();
        var services = client.services(device,auth);
        var recording = services.get(RecordingClient.RECORDING_SERVICE);
        var replay = services.get(RecordingClient.REPLAY_SERVICE);
        if (recording == null || replay == null) throw new AssertionError("Missing configured recording/replay services");
        var recordings = new RecordingClient(client,recording,replay);
        var found = recordings.list(auth);
        if (found.size()!=1 || !found.get(0).token().equals("lab-replay")) throw new AssertionError("Missing archive fixture");
        var uri = recordings.replayUri(found.get(0).token(),auth);
        if (!uri.getPath().endsWith("/archive")) throw new AssertionError("Replay URI is not archive media");
        try {
            recordings.replayUri("not-a-recording",auth);
            throw new AssertionError("Unknown recording accepted");
        } catch (OnvifClient.OnvifException rejected) {
            if (rejected.status()!=400) throw rejected;
        }
        System.out.println(uri);
    }
}
