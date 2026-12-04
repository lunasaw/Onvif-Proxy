package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Optional Recording and Replay SOAP services. This class does not create archive media. */
public final class RecordingClient {
    public static final String RECORDING_SERVICE = "http://www.onvif.org/ver10/recording/wsdl";
    public static final String REPLAY_SERVICE = "http://www.onvif.org/ver10/replay/wsdl";

    public record Recording(String token, String content) {}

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
