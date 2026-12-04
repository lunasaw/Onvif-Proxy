package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.w3c.dom.Element;

/** Direct single-request PTZ operations on a device that advertises the PTZ service. */
public final class PtzClient {
    public static final String SERVICE = "http://www.onvif.org/ver20/ptz/wsdl";
    private static final String SCHEMA = "http://www.onvif.org/ver10/schema";
    private final OnvifClient transport;
    private final URI endpoint;

    public record Vector(double pan, double tilt, double zoom) {
        public Vector {
            if (!Double.isFinite(pan) || !Double.isFinite(tilt) || !Double.isFinite(zoom)) {
                throw new IllegalArgumentException("PTZ coordinates must be finite");
            }
        }
    }
    public record Status(Vector position, String panTiltState, String zoomState, String utc) {}
    public record Preset(String token, String name, Vector position) {}

    public PtzClient(OnvifClient transport, URI endpoint) {
        this.transport = Objects.requireNonNull(transport);
        this.endpoint = Objects.requireNonNull(endpoint);
    }

    public Status status(String profile, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        var result = invoke("GetStatus", profile(profile),auth);
        var move = Xml.first(result,SCHEMA,"MoveStatus");
        return new Status(vector(Xml.first(result,SCHEMA,"Position")), Xml.text(move,"PanTilt"),
            Xml.text(move,"Zoom"),Xml.text(result,"UtcTime"));
    }

    public void absoluteMove(String profile, Vector position, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        invoke("AbsoluteMove",profile(profile)+encodedVector("Position",position),auth);
    }

    public void relativeMove(String profile, Vector translation, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        invoke("RelativeMove",profile(profile)+encodedVector("Translation",translation),auth);
    }

    public void continuousMove(String profile, Vector velocity, Duration timeout, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(60)) > 0) {
            throw new IllegalArgumentException("Provide a positive PTZ move timeout of at most 60 seconds");
        }
        invoke("ContinuousMove",profile(profile)+encodedVector("Velocity",velocity)+field("Timeout",timeout.toString()),auth);
    }

    public void stop(String profile, boolean panTilt, boolean zoom, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        invoke("Stop",profile(profile)+field("PanTilt",Boolean.toString(panTilt))+field("Zoom",Boolean.toString(zoom)),auth);
    }

    public List<Preset> presets(String profile, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        var result = invoke("GetPresets",profile(profile),auth);
        var list = new ArrayList<Preset>();
        for (var p : Xml.elements(result,SERVICE,"Preset",256)) {
            String token = p.getAttribute("token");
            if (!token.isBlank()) list.add(new Preset(token,Xml.text(p,"Name"),vector(Xml.first(p,SCHEMA,"PTZPosition"))));
        }
        return List.copyOf(list);
    }

    /** null existingToken creates a new preset. Supply an existing token to update it. */
    public String setPreset(String profile, String name, String existingToken, OnvifClient.Credentials auth)
            throws IOException, InterruptedException {
        String command = profile(profile)+field("PresetName",value(name));
        if (existingToken != null) command += field("PresetToken",value(existingToken));
        String token = Xml.text(invoke("SetPreset",command,auth),"PresetToken");
        if (token.isBlank()) throw new OnvifClient.OnvifException(200,"Camera did not return a preset token");
        return token;
    }

    public void gotoPreset(String profile, String preset, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        invoke("GotoPreset",profile(profile)+field("PresetToken",value(preset)),auth);
    }

    public void removePreset(String profile, String preset, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        invoke("RemovePreset",profile(profile)+field("PresetToken",value(preset)),auth);
    }

    private Element invoke(String operation, String payload, OnvifClient.Credentials auth) throws IOException, InterruptedException {
        return transport.call(endpoint,SERVICE,operation,payload,auth);
    }

    private static String profile(String token) { return field("ProfileToken",value(token)); }

    private static String value(String text) {
        if (text == null || text.isBlank() || text.length() > 256) throw new IllegalArgumentException("A short PTZ token or name is required");
        return text;
    }

    private static String field(String name, String content) {
        return "<m:"+name+">"+Xml.escape(content)+"</m:"+name+">";
    }

    private static String encodedVector(String kind, Vector vector) {
        return "<m:"+kind+"><tt:PanTilt x=\""+vector.pan+"\" y=\""+vector.tilt+"\"/><tt:Zoom x=\""+vector.zoom+"\"/></m:"+kind+">";
    }

    private static Vector vector(Element root) throws OnvifClient.OnvifException {
        if (root == null) return null; // ONVIF allows a device to omit an unsupported axis or status field.
        Element xy = Xml.first(root,SCHEMA,"PanTilt"), zoom = Xml.first(root,SCHEMA,"Zoom");
        try {
            return new Vector(axis(xy,"x"),axis(xy,"y"),axis(zoom,"x"));
        } catch (IllegalArgumentException ex) {
            throw new OnvifClient.OnvifException(200,"Camera returned an invalid PTZ position");
        }
    }

    private static double axis(Element node, String attr) {
        return node == null || !node.hasAttribute(attr) ? 0 : Double.parseDouble(node.getAttribute(attr));
    }
}
