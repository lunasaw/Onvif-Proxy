package io.github.lunasaw.onvif.server;

import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Optional legacy fixture or a host-owned catalog with request-time replay resolution. */
final class OnvifReplay implements AutoCloseable {
    static final String RECORDING_PATH = "/onvif/recording_service";
    static final String REPLAY_PATH = "/onvif/replay_service";
    static final String TOKEN = "lab-replay";

    private final RecordingProvider provider;
    private final boolean authenticated;
    private final URI source;
    private final String deviceEndpoint;

    private final OnvifRecordingSearch search;
    private final OnvifRecordingJob job;

    OnvifReplay(URI source, String deviceEndpoint, Instant start, Instant end, Path recordingDirectory) {
        this.provider = null;
        this.authenticated = false;
        this.source = source;
        this.deviceEndpoint = deviceEndpoint;
        this.job = recordingDirectory == null ? null : new OnvifRecordingJob(recordingDirectory);
        this.search = job != null ? new OnvifRecordingSearch(job::archive, deviceEndpoint) : start == null ? null
            : new OnvifRecordingSearch(() -> new OnvifRecordingJob.Archive(start, end), deviceEndpoint);
    }

    OnvifReplay(RecordingProvider provider, String deviceEndpoint, boolean authenticated) {
        this.provider = Objects.requireNonNull(provider);
        this.authenticated = authenticated;
        this.source = null;
        this.deviceEndpoint = deviceEndpoint;
        this.job = null;
        this.search = new OnvifRecordingSearch(provider, deviceEndpoint);
    }

    boolean enabled() { return provider != null || source != null; }
    boolean searchEnabled() { return search != null; }
    boolean acceptsPath(String path) {
        return (enabled() && (RECORDING_PATH.equals(path) || REPLAY_PATH.equals(path)))
            || (searchEnabled() && OnvifRecordingSearch.PATH.equals(path));
    }

    Reply dispatch(String path, Element operation) {
        try {
            return route(path, operation);
        } catch (IllegalArgumentException | UnsupportedOperationException invalid) {
            return fault(400, "Invalid or unsupported recording request");
        } catch (RuntimeException unavailable) {
            return fault(500, "Recording service unavailable");
        }
    }

    private Reply route(String path, Element operation) {
        if (provider != null) {
            // The supported operations have only singleton top-level arguments.
            // Never choose between contradictory job modes or recording identities.
            var known = new java.util.HashSet<String>();
            for (var n = operation.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element field && (!operation.getNamespaceURI().equals(field.getNamespaceURI())
                        || !known.add(field.getLocalName())))
                    return fault(400, "Unexpected recording argument");
            }
        }
        if (searchEnabled() && OnvifRecordingSearch.PATH.equals(path)) return search.dispatch(operation);
        if (provider != null) return external(path, operation);
        if (RECORDING_PATH.equals(path)) {
            if (job != null) {
                Reply result = job.dispatch(operation);
                if (result != null) return result;
            }
            if (tag(operation, RECORDING, "GetServiceCapabilities")) {
                return success("<trc:GetServiceCapabilitiesResponse><trc:Capabilities DynamicRecordings=\"false\" "
                    + "DynamicTracks=\"false\" MaxRecordings=\"1\" MaxRecordingJobs=\"" + (job == null ? 0 : 1) + "\"/>"
                    + "</trc:GetServiceCapabilitiesResponse>");
            }
            if (tag(operation, RECORDING, "GetRecordings")) {
                return success("<trc:GetRecordingsResponse><trc:RecordingItem>" + element("tt:RecordingToken", TOKEN)
                    + configuration("tt:Configuration") + "<tt:Tracks/></trc:RecordingItem></trc:GetRecordingsResponse>");
            }
            if (tag(operation, RECORDING, "GetRecordingConfiguration")) {
                if (!TOKEN.equals(value(operation, RECORDING, "RecordingToken"))) return fault(400, "Unknown recording token");
                return success("<trc:GetRecordingConfigurationResponse>" + configuration("trc:RecordingConfiguration")
                    + "</trc:GetRecordingConfigurationResponse>");
            }
        } else if (REPLAY_PATH.equals(path)) {
            if (tag(operation, REPLAY, "GetServiceCapabilities")) {
                return success("<trp:GetServiceCapabilitiesResponse><trp:Capabilities ReversePlayback=\"false\"/>"
                    + "</trp:GetServiceCapabilitiesResponse>");
            }
            if (tag(operation, REPLAY, "GetReplayUri")) {
                if (!TOKEN.equals(value(operation, REPLAY, "RecordingToken"))) return fault(400, "Unknown recording token");
                if (job != null && job.archive() == null) return fault(400, "No finalized archive for replay");
                var setup = child(operation, REPLAY, "StreamSetup");
                if (setup != null && !"RTP-Unicast".equals(value(setup, TYPES, "Stream"))) {
                    return fault(400, "Lab replay only supports unicast RTSP");
                }
                return success("<trp:GetReplayUriResponse>" + element("trp:Uri", source.toASCIIString()) + "</trp:GetReplayUriResponse>");
            }
        }
        return fault(400, "Operation not supported by this replay lab");
    }

    private Reply external(String path, Element op) {
        if (RECORDING_PATH.equals(path)) {
            if (tag(op, RECORDING, "GetServiceCapabilities")) {
                int jobs = authenticated ? provider.jobs().size() : 0;
                return success("<trc:GetServiceCapabilitiesResponse><trc:Capabilities DynamicRecordings=\"false\" "
                    + "DynamicTracks=\"false\" MaxRecordingJobs=\"" + jobs + "\"/></trc:GetServiceCapabilitiesResponse>");
            }
            if (tag(op, RECORDING, "GetRecordings")) {
                var body = new StringBuilder("<trc:GetRecordingsResponse>");
                for (var row : search.catalog()) {
                    body.append("<trc:RecordingItem>").append(element("tt:RecordingToken", row.token()))
                        .append(configuration("tt:Configuration", row))
                        .append("<tt:Tracks><tt:Track>").append(element("tt:TrackToken", row.trackToken()))
                        .append("<tt:Configuration><tt:TrackType>Video</tt:TrackType><tt:Description>Archive video</tt:Description>")
                        .append("</tt:Configuration></tt:Track></tt:Tracks></trc:RecordingItem>");
                }
                return success(body.append("</trc:GetRecordingsResponse>").toString());
            }
            if (tag(op, RECORDING, "GetRecordingConfiguration")) {
                var row = search.recording(value(op, RECORDING, "RecordingToken"));
                return success("<trc:GetRecordingConfigurationResponse>" + configuration("trc:RecordingConfiguration", row)
                    + "</trc:GetRecordingConfigurationResponse>");
            }
            if (authenticated) {
                var result = OnvifRecordingJob.dispatch(provider, op);
                if (result != null) return result;
            }
        } else if (REPLAY_PATH.equals(path)) {
            if (tag(op, REPLAY, "GetServiceCapabilities")) {
                return success("<trp:GetServiceCapabilitiesResponse><trp:Capabilities ReversePlayback=\"false\"/>"
                    + "</trp:GetServiceCapabilitiesResponse>");
            }
            if (tag(op, REPLAY, "GetReplayUri")) {
                var setup = child(op, REPLAY, "StreamSetup");
                if (setup == null || !"RTP-Unicast".equals(value(setup, TYPES, "Stream"))
                        || !"RTSP".equals(value(child(setup, TYPES, "Transport"), TYPES, "Protocol")))
                    return fault(400, "Replay requires unicast RTSP");
                var item = search.recording(value(op, REPLAY, "RecordingToken"));
                URI uri = provider.replay(item);
                if (uri == null || !"rtsp".equals(uri.getScheme()) || uri.getPort() == 0 || uri.getPort() > 65535
                        || !URI.create(deviceEndpoint).getHost().equals(uri.getHost()) || uri.getRawUserInfo() != null
                        || uri.getRawFragment() != null || uri.getRawPath() == null || uri.getRawPath().length() < 2
                        || uri.toASCIIString().length() > 1024)
                    return fault(500, "Unavailable archive URI");
                return success("<trp:GetReplayUriResponse>" + element("trp:Uri", uri.toASCIIString()) + "</trp:GetReplayUriResponse>");
            }
        }
        return fault(400, "Recording operation not supported");
    }

    private String configuration(String name, RecordingProvider.Recording row) {
        return "<" + name + ">" + search.source(row) + element("tt:Content", row.content())
            + "<tt:MaximumRetentionTime>PT0S</tt:MaximumRetentionTime></" + name + ">";
    }

    @Override public void close() {
        if (job != null) job.close();
        if (search != null) search.close();
    }

    private String configuration(String name) {
        return "<" + name + "><tt:Source><tt:SourceId>urn:voglander:lab:replay</tt:SourceId>"
            + "<tt:Name>Configured replay fixture</tt:Name><tt:Location>Isolated lab</tt:Location>"
            + element("tt:Description", job == null ? "External RTSP source supplied by the operator" : "Synthetic camera recording job")
            + element("tt:Address", deviceEndpoint) + "</tt:Source>"
            + element("tt:Content", job == null ? "Read-only external archive" : "Synthetic camera recording")
            + "<tt:MaximumRetentionTime>PT0S</tt:MaximumRetentionTime></" + name + ">";
    }
}
