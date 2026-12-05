package io.github.lunasaw.onvif.server;

import java.net.URI;
import java.time.Instant;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Exposes a caller-supplied replay source without claiming to record or index media. */
final class OnvifReplay {
    static final String RECORDING_PATH = "/onvif/recording_service";
    static final String REPLAY_PATH = "/onvif/replay_service";
    static final String TOKEN = "lab-replay";

    private final URI source;
    private final String deviceEndpoint;

    private final OnvifRecordingSearch search;

    OnvifReplay(URI source, String deviceEndpoint, Instant start, Instant end) {
        this.source = source;
        this.deviceEndpoint = deviceEndpoint;
        this.search = start == null ? null : new OnvifRecordingSearch(start, end, deviceEndpoint);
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
            if (tag(operation, RECORDING, "GetServiceCapabilities")) {
                return success("<trc:GetServiceCapabilitiesResponse><trc:Capabilities DynamicRecordings=\"false\" "
                    + "DynamicTracks=\"false\" MaxRecordings=\"1\" MaxRecordingJobs=\"0\"/>"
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
                var setup = child(operation, REPLAY, "StreamSetup");
                if (setup != null && !"RTP-Unicast".equals(value(setup, TYPES, "Stream"))) {
                    return fault(400, "Lab replay only supports unicast RTSP");
                }
                return success("<trp:GetReplayUriResponse>" + element("trp:Uri", source.toASCIIString()) + "</trp:GetReplayUriResponse>");
            }
        }
        return fault(400, "Operation not supported by this replay lab");
    }

    private String configuration(String name) {
        return "<" + name + "><tt:Source><tt:SourceId>urn:voglander:lab:replay</tt:SourceId>"
            + "<tt:Name>Configured replay fixture</tt:Name><tt:Location>Isolated lab</tt:Location>"
            + "<tt:Description>External RTSP source supplied by the operator</tt:Description>"
            + element("tt:Address", deviceEndpoint) + "</tt:Source>"
            + "<tt:Content>Read-only catalog entry; no archive or retention managed by this simulator</tt:Content>"
            + "<tt:MaximumRetentionTime>PT0S</tt:MaximumRetentionTime></" + name + ">";
    }
}
