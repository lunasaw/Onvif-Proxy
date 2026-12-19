package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import io.github.lunasaw.onvif.server.RecordingProvider.Recording;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Each search owns one immutable catalog snapshot, a cursor and a bounded monotonic lease. */
final class OnvifRecordingSearch {
    static final String PATH = "/onvif/search_service";
    private static final String SOURCE_ID = "urn:voglander:lab:replay";
    private static final int MAX_SESSIONS = 32;
    private static final int MAX_PAGE = 64;
    private final Supplier<List<Recording>> rows;
    private final String address;
    private final Map<String, Session> sessions = new HashMap<>();
    private boolean closed;

    private static final class Session {
        final long lifetime;
        final List<Recording> results;
        final Instant endpoint;
        long expires;
        int offset;

        Session(Duration keepAlive, List<Recording> results, Instant endpoint) {
            lifetime = keepAlive.toNanos();
            expires = System.nanoTime() + lifetime;
            this.results = results;
            this.endpoint = endpoint;
        }
    }

    OnvifRecordingSearch(Supplier<OnvifRecordingJob.Archive> archiveSupplier, String address) {
        this.address = address;
        this.rows = () -> {
            var archive = archiveSupplier.get();
            return archive == null ? List.of() : List.of(new Recording(OnvifReplay.TOKEN, "video",
                SOURCE_ID, "Configured replay fixture", "Read-only archive", archive.start(), archive.end()));
        };
    }

    OnvifRecordingSearch(RecordingProvider provider, String address) {
        this.address = address;
        this.rows = provider::recordings;
    }

    List<Recording> catalog() {
        var result = List.copyOf(rows.get());
        var known = new HashSet<String>();
        if (result.size() > 4096 || result.stream().anyMatch(row -> !known.add(row.token())))
            throw new IllegalStateException("Invalid recording catalog");
        return result.stream().sorted(Comparator.comparing(Recording::start).thenComparing(Recording::token)).toList();
    }

    Recording recording(String token) {
        return catalog().stream().filter(r -> r.token().equals(token)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown recording token"));
    }

    synchronized void close() { closed = true; sessions.clear(); }

    synchronized Reply dispatch(Element op) {
        if (closed) return fault(400, "Search service closed");
        long now = System.nanoTime();
        sessions.values().removeIf(session -> now - session.expires >= 0);
        if (tag(op, SEARCH, "GetServiceCapabilities")) {
            return success("<tse:GetServiceCapabilitiesResponse><tse:Capabilities MetadataSearch=\"false\""
                + " GeneralStartEvents=\"false\" ImageSearch=\"false\" NLSearch=\"false\"/></tse:GetServiceCapabilitiesResponse>");
        }
        if (tag(op, SEARCH, "GetRecordingInformation")) {
            var row = recording(value(op, SEARCH, "RecordingToken"));
            return success("<tse:GetRecordingInformationResponse>" + info("tse:RecordingInformation", row)
                + "</tse:GetRecordingInformationResponse>");
        }
        if (tag(op, SEARCH, "FindRecordings")) return find(op);
        if (!(tag(op, SEARCH, "GetSearchState") || tag(op, SEARCH, "GetRecordingSearchResults")
                || tag(op, SEARCH, "EndSearch"))) return fault(400, "Search operation is not implemented");
        String token = value(op, SEARCH, "SearchToken");
        var session = sessions.get(token);
        if (session == null) return fault(400, "Unknown or expired search token");
        if (tag(op, SEARCH, "EndSearch")) {
            sessions.remove(token);
            return success("<tse:EndSearchResponse>" + element("tse:Endpoint", session.endpoint.toString()) + "</tse:EndSearchResponse>");
        }
        if (tag(op, SEARCH, "GetSearchState")) {
            session.expires = now + session.lifetime;
            // Collecting the snapshot is synchronous. Page consumption is tracked separately.
            return success("<tse:GetSearchStateResponse><tse:State>Completed</tse:State></tse:GetSearchStateResponse>");
        }
        int count;
        try {
            int min = positive(op, "MinResults", 1);
            int max = positive(op, "MaxResults", MAX_PAGE);
            String wait = value(op, SEARCH, "WaitTime");
            if (min > max || min > MAX_PAGE || (!wait.isEmpty() && Duration.parse(wait).isNegative()))
                return fault(400, "Invalid page bounds");
            count = Math.min(max, MAX_PAGE);
        } catch (RuntimeException invalid) {
            return fault(400, "Invalid page bounds");
        }
        session.expires = now + session.lifetime;
        int end = Math.min(session.results.size(), session.offset + count);
        var result = new StringBuilder();
        for (var row : session.results.subList(session.offset, end)) result.append(info("tt:RecordingInformation", row));
        session.offset = end;
        return success("<tse:GetRecordingSearchResultsResponse><tse:ResultList>"
            + element("tt:SearchState", end == session.results.size() ? "Completed" : "Searching")
            + result + "</tse:ResultList></tse:GetRecordingSearchResultsResponse>");
    }

    private static int positive(Element op, String parameter, int fallback) {
        var field = child(op, SEARCH, parameter);
        if (field == null) return fallback;
        int result = Integer.parseInt(field.getTextContent());
        if (result < 1) throw new IllegalArgumentException("Positive bound required");
        return result;
    }

    private Reply find(Element op) {
        var scope = child(op, SEARCH, "Scope");
        if (scope == null) return fault(400, "A recording scope is required");
        var tokens = new HashSet<String>();
        var sources = new HashSet<String>();
        for (var n = scope.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element field)) continue;
            if (tag(field, TYPES, "IncludedRecordings") && !field.getTextContent().isBlank())
                tokens.add(field.getTextContent().strip());
            else if (tag(field, TYPES, "IncludedSources") && !value(field, TYPES, "Token").isBlank())
                sources.add(value(field, TYPES, "Token").strip());
            else return fault(400, "Unsupported recording scope");
        }
        Duration keepAlive;
        int max;
        try {
            keepAlive = Duration.parse(value(op, SEARCH, "KeepAliveTime"));
            max = positive(op, "MaxMatches", Integer.MAX_VALUE);
            if (keepAlive.isNegative() || keepAlive.isZero() || keepAlive.compareTo(Duration.ofMinutes(5)) > 0)
                return fault(400, "Invalid search lease");
        } catch (RuntimeException invalid) {
            return fault(400, "Invalid search bounds");
        }
        if (sessions.size() >= MAX_SESSIONS) return fault(500, "Search capacity exhausted");
        // The WSDL does not accept from/to on FindRecordings. The client intersects each
        // returned coverage interval with the requested UTC window, including across pages.
        var catalog = catalog();
        var matches = catalog.stream().filter(r -> tokens.isEmpty() || tokens.contains(r.token()))
            .filter(r -> sources.isEmpty() || sources.contains(r.sourceId())).limit(max).toList();
        var endpoint = catalog.stream().map(Recording::end).max(Comparator.naturalOrder()).orElseGet(Instant::now);
        String token = UUID.randomUUID().toString();
        sessions.put(token, new Session(keepAlive, matches, endpoint));
        return success("<tse:FindRecordingsResponse>" + element("tse:SearchToken", token) + "</tse:FindRecordingsResponse>");
    }

    String source(Recording row) {
        return "<tt:Source>" + element("tt:SourceId", row.sourceId()) + element("tt:Name", row.name())
            + "<tt:Location>Isolated lab</tt:Location><tt:Description>Externally supplied archive</tt:Description>"
            + element("tt:Address", address) + "</tt:Source>";
    }

    private String info(String wrapper, Recording row) {
        return "<" + wrapper + ">" + element("tt:RecordingToken", row.token()) + source(row)
            + element("tt:EarliestRecording", row.start().toString()) + element("tt:LatestRecording", row.end().toString())
            + element("tt:Content", row.content()) + "<tt:Track>" + element("tt:TrackToken", row.trackToken())
            + "<tt:TrackType>Video</tt:TrackType><tt:Description>Archive video</tt:Description>"
            + element("tt:DataFrom", row.start().toString()) + element("tt:DataTo", row.end().toString())
            + "</tt:Track><tt:RecordingStatus>Stopped</tt:RecordingStatus></" + wrapper + ">";
    }
}
