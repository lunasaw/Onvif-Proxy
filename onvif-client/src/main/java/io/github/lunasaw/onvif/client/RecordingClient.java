package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Optional Recording and Replay SOAP services. This class does not create archive media. */
public final class RecordingClient {
    public static final String RECORDING_SERVICE = "http://www.onvif.org/ver10/recording/wsdl";
    public static final String SEARCH_SERVICE = "http://www.onvif.org/ver10/search/wsdl";
    private static final String TYPES = "http://www.onvif.org/ver10/schema";
    private static final int RESULTS_PER_PAGE = 64;
    public static final String REPLAY_SERVICE = "http://www.onvif.org/ver10/replay/wsdl";

    public record Recording(String token, String content) {}
    public record Job(String token, String recordingToken, String mode) {}
    public record JobState(String recordingToken, String state) {}
    public enum Mode { Active, Idle }

    /** Recording coverage (not a guarantee there are no gaps within this interval). */
    public record Coverage(String token, String content, Instant earliest, Instant latest, String status) {}


    private final OnvifClient transport;
    private final URI recording;
    private final URI replay;

    public RecordingClient(OnvifClient transport, URI recording, URI replay) {
        this.transport = Objects.requireNonNull(transport);
        this.recording = Objects.requireNonNull(recording);
        this.replay = Objects.requireNonNull(replay);
    }

    public List<Recording> list(OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        var response = transport.call(recording, RECORDING_SERVICE, "GetRecordings", "", credentials);
        var result = new ArrayList<Recording>();
        for (var row : Xml.elements(response, RECORDING_SERVICE, "RecordingItem", 256)) {
            String token = Xml.text(row,"RecordingToken");
            if (!token.isBlank() && token.length()<=256) result.add(new Recording(token,Xml.text(row,"Content")));
        }
        return List.copyOf(result);
    }

    /**
     * Finds recordings overlapping [from, to). FindRecordings has no time-range arguments:
     * filter the catalog bounds locally. Never substitute the live stream for missing archive data.
     * A missing Search service is an error; recordings with unknown timestamps are not matches.
     */
    public List<Coverage> search(URI searchService, Instant from, Instant to,
                                 OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        OnvifClient.vettedMediaEndpoint(recording, Objects.requireNonNull(searchService).toASCIIString());
        if (from == null || to == null || !from.isBefore(to)) {
            throw new IllegalArgumentException("Choose an increasing UTC interval");
        }
        var response = transport.call(searchService, SEARCH_SERVICE, "FindRecordings",
            "<m:Scope/><m:KeepAliveTime>PT10S</m:KeepAliveTime>", credentials);
        String token = Xml.text(response, "SearchToken");
        if (token.isEmpty() || token.length() > 256) throw new IOException("Invalid ONVIF search token");
        try (var session = new SearchSession(searchService, token, credentials)) {
            var matches = new ArrayList<Coverage>();
            for (int page = 0; page < 16; page++) {
                var result = session.next();
                var rows = Xml.elements(result, TYPES, "RecordingInformation", RESULTS_PER_PAGE + 1);
                if (rows.size() > RESULTS_PER_PAGE) throw new IOException("ONVIF recording search page exceeds requested size");
                for (var row : rows) {
                    String recordingToken = Xml.text(row, "RecordingToken");
                    if (recordingToken.isBlank() || recordingToken.length() > 256) continue;
                    Instant earliest = time(Xml.text(row, "EarliestRecording"));
                    Instant latest = time(Xml.text(row, "LatestRecording"));
                    if (earliest != null && latest != null && earliest.isBefore(latest)
                            && earliest.isBefore(to) && from.isBefore(latest)) {
                        matches.add(new Coverage(recordingToken, Xml.text(row, "Content"), earliest, latest,
                            Xml.text(row, "RecordingStatus")));
                    }
                }
                String state = Xml.text(result, "SearchState");
                if ("Completed".equals(state)) return List.copyOf(matches);
                if (!"Searching".equals(state) && !"Queued".equals(state)) {
                    throw new IOException("ONVIF recording search did not complete");
                }
            }
            throw new IOException("ONVIF recording search exceeded bounded polling limit");
        }
    }

    private static Instant time(String value) throws IOException {
        if (value.isEmpty()) return null;
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException invalid) {
            throw new IOException("Invalid ONVIF recording timestamp", invalid);
        }
    }

    private final class SearchSession implements AutoCloseable {
        private final URI endpoint;
        private final String tokenXml;
        private final OnvifClient.Credentials credentials;

        SearchSession(URI endpoint, String token, OnvifClient.Credentials credentials) {
            this.endpoint = endpoint;
            this.tokenXml = "<m:SearchToken>" + Xml.escape(token) + "</m:SearchToken>";
            this.credentials = credentials;
        }

        org.w3c.dom.Element next() throws IOException, InterruptedException {
            return transport.call(endpoint, SEARCH_SERVICE, "GetRecordingSearchResults",
                tokenXml + "<m:MinResults>1</m:MinResults><m:MaxResults>" + RESULTS_PER_PAGE
                    + "</m:MaxResults><m:WaitTime>PT1S</m:WaitTime>", credentials);
        }

        @Override public void close() throws IOException, InterruptedException {
            transport.call(endpoint, SEARCH_SERVICE, "EndSearch", tokenXml, credentials);
        }
    }

    public List<Job> jobs(OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        var response = transport.call(recording, RECORDING_SERVICE, "GetRecordingJobs", "", credentials);
        var jobs = new ArrayList<Job>();
        for (var row : Xml.elements(response, RECORDING_SERVICE, "JobItem", 256)) {
            String token = Xml.text(row, "JobToken");
            if (!token.isBlank() && token.length() <= 256) {
                jobs.add(new Job(token, Xml.text(row, "RecordingToken"), Xml.text(row, "Mode")));
            }
        }
        return List.copyOf(jobs);
    }

    public void setJobMode(String token, Mode mode, OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        transport.call(recording, RECORDING_SERVICE, "SetRecordingJobMode", jobToken(token)
            + "<m:Mode>" + Objects.requireNonNull(mode) + "</m:Mode>", credentials);
    }

    public JobState jobState(String token, OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        var response = transport.call(recording, RECORDING_SERVICE, "GetRecordingJobState", jobToken(token), credentials);
        var state = Xml.first(response, RECORDING_SERVICE, "State");
        String status = Xml.text(state, "State");
        String recordingToken = Xml.text(state, "RecordingToken");
        if (recordingToken.isBlank() || status.isBlank()) throw new IOException("Invalid ONVIF recording job state");
        return new JobState(recordingToken, status);
    }

    private static String jobToken(String token) {
        if (token == null || token.isBlank() || token.length() > 256)
            throw new IllegalArgumentException("Choose a valid recording job token");
        return "<m:JobToken>" + Xml.escape(token) + "</m:JobToken>";
    }

    public URI replayUri(String recordingToken, OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        if (recordingToken == null || recordingToken.isBlank() || recordingToken.length()>256) {
            throw new IllegalArgumentException("Choose a valid recording token");
        }
        String body = "<m:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol>"
            + "</tt:Transport></m:StreamSetup><m:RecordingToken>" + Xml.escape(recordingToken) + "</m:RecordingToken>";
        return OnvifClient.vettedRtsp(replay,
            Xml.text(transport.call(replay,REPLAY_SERVICE,"GetReplayUri",body,credentials),"Uri"));
    }
}
