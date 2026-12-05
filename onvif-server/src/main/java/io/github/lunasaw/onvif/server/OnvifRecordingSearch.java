package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Read-only index of one externally supplied, time-bounded lab recording. */
final class OnvifRecordingSearch {
    static final String PATH = "/onvif/search_service";
    private static final String SOURCE_ID = "urn:voglander:lab:replay";
    private static final int MAX_SESSIONS = 32;
    private final Supplier<OnvifRecordingJob.Archive> archiveSupplier;
    private final String address;
    private final Map<String, Session> sessions = new HashMap<>();

    private static final class Session {
        final Duration keepAlive;
        Instant expiry;
        OnvifRecordingJob.Archive pending;
        final Instant endpoint;
        Session(Duration keepAlive, Instant now, OnvifRecordingJob.Archive pending, Instant endpoint) {
            this.keepAlive = keepAlive;
            this.expiry = now.plus(keepAlive);
            this.pending = pending;
            this.endpoint = endpoint;
        }
    }

    OnvifRecordingSearch(Supplier<OnvifRecordingJob.Archive> archiveSupplier, String address) {
        this.archiveSupplier = archiveSupplier;
        this.address = address;
    }

    synchronized Reply dispatch(Element op) {
        Instant now = Instant.now();
        sessions.values().removeIf(session -> !now.isBefore(session.expiry));
        if (tag(op, SEARCH, "GetServiceCapabilities")) {
            return success("<tse:GetServiceCapabilitiesResponse><tse:Capabilities MetadataSearch=\"false\""
                + " GeneralStartEvents=\"false\" ImageSearch=\"false\" NLSearch=\"false\"/></tse:GetServiceCapabilitiesResponse>");
        }
        if (tag(op, SEARCH, "GetRecordingInformation")) {
            if (!OnvifReplay.TOKEN.equals(value(op, SEARCH, "RecordingToken"))) return fault(400, "Unknown recording token");
            var archive = archiveSupplier.get();
            if (archive == null) return fault(400, "Recording not finalized");
            return success("<tse:GetRecordingInformationResponse>" + info("tse:RecordingInformation", archive)
                + "</tse:GetRecordingInformationResponse>");
        }
        if (tag(op, SEARCH, "FindRecordings")) {
            var scope = child(op, SEARCH, "Scope");
            if (scope == null || child(scope, TYPES, "RecordingInformationFilter") != null
                    || child(scope, TYPES, "IncludedSources") != null || child(scope, TYPES, "Extension") != null) {
                return fault(400, "Only an all-recordings or token-only scope is implemented");
            }
            Duration keepAlive;
            try {
                keepAlive = Duration.parse(value(op, SEARCH, "KeepAliveTime"));
                String max = value(op, SEARCH, "MaxMatches");
                if (keepAlive.isNegative() || keepAlive.isZero() || keepAlive.compareTo(Duration.ofMinutes(5)) > 0
                        || (!max.isEmpty() && Integer.parseInt(max) < 1)) {
                    return fault(400, "Invalid search bounds");
                }
            } catch (RuntimeException invalid) {
                return fault(400, "Invalid search bounds");
            }
            if (sessions.size() >= MAX_SESSIONS) return fault(500, "Search capacity exhausted");
            boolean match = true;
            var tokens = scope.getElementsByTagNameNS(TYPES, "IncludedRecordings");
            if (tokens.getLength() > 0) {
                match = false;
                for (int i = 0; i < tokens.getLength(); i++) {
                    if (OnvifReplay.TOKEN.equals(tokens.item(i).getTextContent().strip())) match = true;
                }
            }
            String token = UUID.randomUUID().toString();
            var archive = archiveSupplier.get();
            sessions.put(token, new Session(keepAlive, now, match ? archive : null, archive == null ? now : archive.end()));
            return success("<tse:FindRecordingsResponse>" + element("tse:SearchToken", token) + "</tse:FindRecordingsResponse>");
        }
        if (!(tag(op, SEARCH, "GetSearchState") || tag(op, SEARCH, "GetRecordingSearchResults")
                || tag(op, SEARCH, "EndSearch"))) return fault(400, "Search operation is not implemented");
        String token = value(op, SEARCH, "SearchToken");
        var session = sessions.get(token);
        if (session == null) return fault(400, "Unknown or expired search token");
        if (tag(op, SEARCH, "EndSearch")) {
            sessions.remove(token);
            return success("<tse:EndSearchResponse>" + element("tse:Endpoint", session.endpoint.toString()) + "</tse:EndSearchResponse>");
        }
        session.expiry = now.plus(session.keepAlive);
        if (tag(op, SEARCH, "GetSearchState")) {
            return success("<tse:GetSearchStateResponse><tse:State>Completed</tse:State></tse:GetSearchStateResponse>");
        }
        String max = value(op, SEARCH, "MaxResults");
        try {
            if (!max.isEmpty() && Integer.parseInt(max) < 1) return fault(400, "Invalid page size");
        } catch (NumberFormatException invalid) {
            return fault(400, "Invalid page size");
        }
        String result = session.pending != null ? info("tt:RecordingInformation", session.pending) : "";
        session.pending = null;
        return success("<tse:GetRecordingSearchResultsResponse><tse:ResultList><tt:SearchState>Completed</tt:SearchState>"
            + result + "</tse:ResultList></tse:GetRecordingSearchResultsResponse>");
    }

    private String info(String wrapper, OnvifRecordingJob.Archive archive) {
        return "<" + wrapper + ">" + element("tt:RecordingToken", OnvifReplay.TOKEN)
            + "<tt:Source>" + element("tt:SourceId", SOURCE_ID) + "<tt:Name>Configured replay fixture</tt:Name>"
            + "<tt:Location>Isolated lab</tt:Location><tt:Description>Externally supplied archive</tt:Description>"
            + element("tt:Address", address) + "</tt:Source>"
            + element("tt:EarliestRecording", archive.start().toString()) + element("tt:LatestRecording", archive.end().toString())
            + "<tt:Content>Read-only archive</tt:Content><tt:Track><tt:TrackToken>video</tt:TrackToken>"
            + "<tt:TrackType>Video</tt:TrackType><tt:Description>Archive video</tt:Description>"
            + element("tt:DataFrom", archive.start().toString()) + element("tt:DataTo", archive.end().toString())
            + "</tt:Track><tt:RecordingStatus>Stopped</tt:RecordingStatus></" + wrapper + ">";
    }
}
