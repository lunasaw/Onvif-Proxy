package io.github.lunasaw.onvif.server;

import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Exposes a caller-supplied replay source without claiming to record or index media. */
final class OnvifReplay implements AutoCloseable {
    static final String RECORDING_PATH = "/onvif/recording_service";
    static final String REPLAY_PATH = "/onvif/replay_service";
    static final String TOKEN = "lab-replay";

    private final URI source;
    private final String deviceEndpoint;

    private final OnvifRecordingSearch search;
    private final OnvifRecordingJob job;

    OnvifReplay(URI source, String deviceEndpoint, Instant start, Instant end, Path recordingDirectory) {
        this.source = source;
        this.deviceEndpoint = deviceEndpoint;
        this.job = recordingDirectory == null ? null : new OnvifRecordingJob(recordingDirectory);
        this.search = job != null ? new OnvifRecordingSearch(job::archive, deviceEndpoint) : start == null ? null
            : new OnvifRecordingSearch(() -> new OnvifRecordingJob.Archive(start, end), deviceEndpoint);
    }

    boolean enabled() { return source != null; }
    boolean searchEnabled() { return search != null; }
    boolean acceptsPath(String path) {
        return (enabled() && (RECORDING_PATH.equals(path) || REPLAY_PATH.equals(path)))
            || (searchEnabled() && OnvifRecordingSearch.PATH.equals(path));
    }

    Reply dispatch(String path, Element operation) {
        if (searchEnabled() && OnvifRecordingSearch.PATH.equals(path)) return search.dispatch(operation);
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

    @Override public void close() { if (job != null) job.close(); }

    private String configuration(String name) {
        return "<" + name + "><tt:Source><tt:SourceId>urn:voglander:lab:replay</tt:SourceId>"
            + "<tt:Name>Configured replay fixture</tt:Name><tt:Location>Isolated lab</tt:Location>"
            + element("tt:Description", job == null ? "External RTSP source supplied by the operator" : "Synthetic camera recording job")
            + element("tt:Address", deviceEndpoint) + "</tt:Source>"
            + element("tt:Content", job == null ? "Read-only external archive" : "Synthetic camera recording")
            + "<tt:MaximumRetentionTime>PT0S</tt:MaximumRetentionTime></" + name + ">";
    }
}
