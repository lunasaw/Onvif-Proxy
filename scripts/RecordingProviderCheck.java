package io.github.lunasaw.onvif.server;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** In-memory SOAP contracts only. No device, listener, network, file or media process. */
public final class RecordingProviderCheck {
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final String DEVICE_URI = "http://127.0.0.1:10000/onvif/device_service";
    private static final String SETUP = "<trp:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>"
        + "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trp:StreamSetup>";
    private static final String JOB = "<trc:JobToken>j</trc:JobToken>";
    private static int count;

    private static final class Catalog implements RecordingProvider {
        final List<Recording> rows = new ArrayList<>();
        boolean active, fail;

        Catalog() {
            for (int i = 3; i >= 0; i--) {
                Instant at = START.plusSeconds(i * 10L);
                rows.add(new Recording("r" + i, "t" + i, "urn:fixture:" + i%2, "One", "A & B",
                    at, at.plusSeconds(5)));
            }
        }

        @Override public List<Recording> recordings() { return List.copyOf(rows); }
        @Override public URI replay(Recording row) {
            return URI.create((row.token().equals("r0") ? "rtsp://127.0.0.2/" : "rtsp://127.0.0.1/") + row.token());
        }
        @Override public List<Job> jobs() {
            return List.of(new Job("j", "r1", active, fail ? State.Error : active ? State.Active : State.Idle));
        }
        @Override public void setMode(Job job, boolean active) {
            if (fail) throw new IllegalStateException("private provider diagnostics");
            if (!job.token().equals("j")) throw new IllegalArgumentException();
            this.active = active;
        }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static Element call(OnvifReplay api, String name, String fields, int status) throws Exception {
        String request = "<" + name + ">" + fields + "</" + name + ">";
        var op = operation(parse(xml(envelope(request))));
        String path = switch (op.getNamespaceURI()) {
            case RECORDING -> OnvifReplay.RECORDING_PATH;
            case REPLAY -> OnvifReplay.REPLAY_PATH;
            case SEARCH -> OnvifRecordingSearch.PATH;
            default -> throw new AssertionError("Unexpected service");
        };
        var reply = api.dispatch(path, op);
        check(reply.status() == status, "Unexpected status for " + name + " (" + reply.status() + ")");
        check(!reply.body().contains("private provider"), "Internal diagnostics leaked");
        var response = operation(parse(xml(envelope(reply.body()))));
        check(status == 200 ? tag(response, op.getNamespaceURI(), op.getLocalName() + "Response")
            : tag(response, S, "Fault"), "Wrong response namespace for " + name);
        count++;
        return response;
    }

    private static String search(OnvifReplay api, String scope, String bounds, String lease) throws Exception {
        String fields = "<tse:Scope>" + scope + "</tse:Scope>" + bounds + element("tse:KeepAliveTime", lease);
        var result = call(api, "tse:FindRecordings", fields, 200);
        String token = value(result, SEARCH, "SearchToken");
        check(!token.isBlank(), "Missing cursor");
        return element("tse:SearchToken", token);
    }

    private static List<Element> page(OnvifReplay api, String token, int limit, String state) throws Exception {
        var result = call(api, "tse:GetRecordingSearchResults", token + element("tse:MaxResults", "" + limit), 200);
        var rows = child(result, SEARCH, "ResultList");
        check(value(rows, TYPES, "SearchState").equals(state), "Unexpected page completion");
        var list = rows.getElementsByTagNameNS(TYPES, "RecordingInformation");
        var visible = new ArrayList<Element>();
        for (int i = 0; i < list.getLength(); i++) visible.add((Element) list.item(i));
        check(visible.size() <= limit, "Page exceeded requested bound");
        return visible;
    }

    private static List<String> matches(List<Element> page, long start, long end) {
        // Same half-open overlap check as RecordingClient.search, after receiving the SOAP page.
        return page.stream().filter(r -> Instant.parse(value(r, TYPES, "EarliestRecording")).isBefore(START.plusSeconds(end))
            && START.plusSeconds(start).isBefore(Instant.parse(value(r, TYPES, "LatestRecording"))))
            .map(r -> value(r, TYPES, "RecordingToken")).toList();
    }

    public static void main(String[] args) throws Exception {
        Catalog catalog = new Catalog();
        try (var api = new OnvifReplay(catalog, DEVICE_URI, true);
             var peer = new OnvifReplay(catalog, DEVICE_URI, false)) {
            var items = call(api, "trc:GetRecordings", "", 200).getElementsByTagNameNS(RECORDING, "RecordingItem");
            check(items.getLength() == 4 && value((Element) items.item(0), TYPES, "RecordingToken").equals("r0"),
                "Sorted recording catalog");
            var config = call(api, "trc:GetRecordingConfiguration", element("trc:RecordingToken", "r1"), 200);
            check(value(child(config, RECORDING, "RecordingConfiguration"), TYPES, "Content").equals("A & B"), "Escaping");
            var info = call(api, "tse:GetRecordingInformation", element("tse:RecordingToken", "r1"), 200);
            var track = child(child(info, SEARCH, "RecordingInformation"), TYPES, "Track");
            check(value(track, TYPES, "TrackToken").equals("t1"), "Track binding");

            String all = search(api, "", "", "PT10S");
            String source = search(api, "<tt:IncludedSources><tt:Token>urn:fixture:1</tt:Token></tt:IncludedSources>", "", "PT10S");
            String one = search(api, "<tt:IncludedRecordings>r2</tt:IncludedRecordings>", "", "PT10S");
            String capped = search(api, "", "<tse:MaxMatches>1</tse:MaxMatches>", "PT10S");
            call(peer, "tse:GetSearchState", all, 400);
            call(api, "tse:GetRecordingSearchResults", all + "<tse:MaxResults>0</tse:MaxResults>", 400);
            var first = page(api, all, 2, "Searching");
            check(matches(first, 0, 40).equals(List.of("r0", "r1")), "First page");
            check(matches(first, 5, 10).isEmpty(), "A gap must not match either endpoint");
            check(matches(first, 4, 11).equals(List.of("r0", "r1")), "Cross-gap coverage");
            check(matches(page(api, source, 2, "Completed"), 0, 40).equals(List.of("r1", "r3")), "Source filter");
            check(matches(page(api, one, 1, "Completed"), 0, 40).equals(List.of("r2")), "Token filter");
            check(matches(page(api, capped, 4, "Completed"), 0, 40).equals(List.of("r0")), "Match cap");
            catalog.rows.remove(0);
            check(matches(page(api, all, 2, "Completed"), 0, 40).equals(List.of("r2", "r3")), "Snapshot isolation");
            check(page(api, all, 2, "Completed").isEmpty(), "Duplicate rows");
            call(api, "tse:EndSearch", all, 200);
            call(api, "tse:GetSearchState", all, 400);
            call(api, "tse:GetSearchState", search(api, "", "", "PT0.000000001S"), 400);

            String replay = SETUP + element("trp:RecordingToken", "r1");
            check(value(call(api, "trp:GetReplayUri", replay, 200), REPLAY, "Uri").equals("rtsp://127.0.0.1/r1"), "Replay route");
            call(api, "trp:GetReplayUri", replay.replace("RTSP", "UDP"), 400);
            call(api, "trp:GetReplayUri", element("trp:RecordingToken", "r1"), 400);
            call(api, "trp:GetReplayUri", SETUP + element("trp:RecordingToken", "r0"), 500);
            call(api, "trp:GetReplayUri", SETUP + element("trp:RecordingToken", "r3"), 400);

            String enable = JOB + element("trc:Mode", "Active");
            call(peer, "trc:SetRecordingJobMode", enable, 400);
            call(api, "trc:SetRecordingJobMode", enable + element("trc:Mode", "Idle"), 400);
            call(api, "trc:SetRecordingJobMode", JOB + element("trc:Mode", "Invalid"), 400);
            check(!catalog.active, "Unexpected mutation");
            var list = call(api, "trc:GetRecordingJobs", "", 200);
            check(value(child(list, RECORDING, "JobItem"), TYPES, "JobToken").equals("j"), "Job listing");
            for (var mode : List.of("Active", "Idle")) {
                call(api, "trc:SetRecordingJobMode", JOB + element("trc:Mode", mode), 200);
                var job = child(call(api, "trc:GetRecordingJobConfiguration", JOB, 200), RECORDING, "JobConfiguration");
                var state = child(call(api, "trc:GetRecordingJobState", JOB, 200), RECORDING, "State");
                check(value(job, TYPES, "Mode").equals(mode) && value(state, TYPES, "State").equals(mode)
                    && value(state, TYPES, "RecordingToken").equals("r1"), "Job readback");
            }
            catalog.fail = true;
            call(api, "trc:SetRecordingJobMode", enable, 500);
            var error = child(call(api, "trc:GetRecordingJobState", JOB, 200), RECORDING, "State");
            check(value(error, TYPES, "State").equals("Error"), "Failed writer must not be active");
        }
        System.out.println("RecordingProvider Mock SOAP contracts passed=" + count + " skipped=0");
    }
}
