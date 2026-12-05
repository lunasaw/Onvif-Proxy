import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.RecordingClient;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

public final class RecordingJobCheck {
    public static void main(String[] args) throws Exception {
        var auth = new OnvifClient.Credentials(System.getenv("ONVIF_USERNAME"), System.getenv("ONVIF_PASSWORD"));
        var transport = new OnvifClient();
        var services = transport.services(URI.create(args[0]), auth);
        var client = new RecordingClient(transport, services.get(RecordingClient.RECORDING_SERVICE),
            services.get(RecordingClient.REPLAY_SERVICE));
        var search = services.get(RecordingClient.SEARCH_SERVICE);
        var archive = Path.of(args[1]);
        var begin = Instant.now();
        var jobs = client.jobs(auth);
        if (jobs.size() != 1 || !"Idle".equals(jobs.get(0).mode()) || Files.exists(archive))
            throw new AssertionError("Fixture must start without a prerecorded substitute");
        var job = jobs.get(0);
        var token = job.token();
        if (!client.search(search, begin.minusSeconds(1), begin.plusSeconds(30), auth).isEmpty()) {
            throw new AssertionError("Unexpected archive before job activation");
        }
        try {
            client.replayUri(job.recordingToken(), auth);
            throw new AssertionError("Unrecorded source advertised as replay media");
        } catch (OnvifClient.OnvifException expected) {
            if (expected.status() != 400) throw expected;
        }
        client.setJobMode(token, RecordingClient.Mode.Active, auth);
        var deadline = Instant.now().plusSeconds(5);
        while (!"Active".equals(client.jobState(token, auth).state())) {
            if (Instant.now().isAfter(deadline)) throw new AssertionError("Recorder never became active");
            Thread.sleep(150);
        }
        if (Files.exists(archive) || !client.search(search, begin, begin.plusSeconds(30), auth).isEmpty()) {
            throw new AssertionError("In-progress media was exposed as a finalized archive");
        }
        Thread.sleep(2400);
        client.setJobMode(token, RecordingClient.Mode.Idle, auth);
        if (!"Idle".equals(client.jobState(token, auth).state()) || !Files.isRegularFile(archive) || Files.size(archive) == 0)
            throw new AssertionError("Stop did not finalize recorded MP4");
        var found = client.search(search, begin, Instant.now().plusSeconds(1), auth);
        if (found.size() != 1 || found.get(0).earliest().isBefore(begin)
                || !found.get(0).token().equals(job.recordingToken())
                || !found.get(0).latest().isAfter(found.get(0).earliest().plusSeconds(1))
                || !"Stopped".equals(found.get(0).status()))
            throw new AssertionError("Search coverage did not reflect just-recorded media");
        if (!client.search(search, found.get(0).latest(), found.get(0).latest().plusSeconds(10), auth).isEmpty())
            throw new AssertionError("Endpoint-touching time interval must be empty");
        System.out.println(client.replayUri(job.recordingToken(), auth));
    }
}
