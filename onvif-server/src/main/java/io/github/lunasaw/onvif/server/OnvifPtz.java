package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** One simulated PTZ head shared by the main and sub Media1 profiles. */
final class OnvifPtz {
    private static final String CONFIG = "ptz-head";
    private static final String NODE = "lab-ptz-node";
    private static final int MAX_PRESETS = 32;
    private static final String SPACE = "http://www.onvif.org/ver10/tptz/";
    private static final String ABS_PT = SPACE + "PanTiltSpaces/PositionGenericSpace";
    private static final String ABS_Z = SPACE + "ZoomSpaces/PositionGenericSpace";
    private static final String REL_PT = SPACE + "PanTiltSpaces/TranslationGenericSpace";
    private static final String REL_Z = SPACE + "ZoomSpaces/TranslationGenericSpace";
    private static final String CONT_PT = SPACE + "PanTiltSpaces/VelocityGenericSpace";
    private static final String CONT_Z = SPACE + "ZoomSpaces/VelocityGenericSpace";

    private Pose pose = new Pose(0, 0, 0);
    private Pose velocity = new Pose(0, 0, 0);
    private long lastMotion;
    private long motionEnd;
    private final Map<String, Preset> presets = new LinkedHashMap<>();

    synchronized Reply dispatch(Element command) {
        if (command == null || !PTZ.equals(command.getNamespaceURI())) return fault(400, "Invalid PTZ request");
        String operation = command.getLocalName();
        try {
            if (switch (operation) {
                case "GetStatus", "AbsoluteMove", "RelativeMove", "ContinuousMove", "Stop",
                     "GetPresets", "SetPreset", "GotoPreset", "RemovePreset" -> true;
                default -> false;
            }) {
                String profile = value(command, PTZ, "ProfileToken");
                if (!"main".equals(profile) && !"sub".equals(profile)) return fault(400, "Unknown media profile");
            }
            integrate(System.nanoTime());
            return switch (operation) {
                case "GetServiceCapabilities" -> reply(operation, "<tptz:Capabilities MoveStatus=\"true\" StatusPosition=\"true\"/>");
                case "GetConfigurations" -> reply(operation, configuration("tptz:PTZConfiguration"));
                case "GetConfiguration" -> CONFIG.equals(value(command, PTZ, "PTZConfigurationToken"))
                    ? reply(operation, configuration("tptz:PTZConfiguration")) : fault(400, "Unknown PTZ configuration");
                case "GetConfigurationOptions" -> CONFIG.equals(value(command, PTZ, "ConfigurationToken"))
                    ? reply(operation, "<tptz:PTZConfigurationOptions>" + spaces("tt:Spaces")
                        + "<tt:PTZTimeout><tt:Min>PT0.001S</tt:Min><tt:Max>PT30S</tt:Max></tt:PTZTimeout>"
                        + "</tptz:PTZConfigurationOptions>") : fault(400, "Unknown PTZ configuration");
                case "GetNodes" -> reply(operation, node("tptz:PTZNode"));
                case "GetNode" -> NODE.equals(value(command, PTZ, "NodeToken"))
                    ? reply(operation, node("tptz:PTZNode")) : fault(400, "Unknown PTZ node");
                case "GetStatus" -> reply(operation, status());
                case "AbsoluteMove" -> move(command, "Position", operation, false);
                case "RelativeMove" -> move(command, "Translation", operation, true);
                case "ContinuousMove" -> continuous(command);
                case "Stop" -> stop(command);
                case "GetPresets" -> reply(operation, presets());
                case "SetPreset" -> setPreset(command);
                case "GotoPreset" -> gotoPreset(command);
                case "RemovePreset" -> removePreset(command);
                default -> fault(400, "Operation not supported by this PTZ lab");
            };
        } catch (IllegalArgumentException ex) {
            return fault(400, ex.getMessage());
        }
    }

    private void integrate(long now) {
        if (velocity.idle()) return;
        long end = now - motionEnd >= 0 ? motionEnd : now;
        if (end - lastMotion > 0) {
            double elapsed = (end - lastMotion) / 1_000_000_000d;
            pose = pose.plus(velocity.times(elapsed)).bounded();
            lastMotion = end;
        }
        if (end == motionEnd) {
            velocity = new Pose(0, 0, 0);
        } else {
            velocity = new Pose(blocked(pose.pan, velocity.pan, -1, 1) ? 0 : velocity.pan,
                blocked(pose.tilt, velocity.tilt, -1, 1) ? 0 : velocity.tilt,
                blocked(pose.zoom, velocity.zoom, 0, 1) ? 0 : velocity.zoom);
        }
    }

    private static boolean blocked(double position, double rate, double low, double high) {
        return (position <= low && rate < 0) || (position >= high && rate > 0);
    }

    private Reply move(Element op, String vectorName, String operation, boolean relative) {
        Vector v = vector(op, vectorName, relative ? REL_PT : ABS_PT, relative ? REL_Z : ABS_Z, relative ? -1 : 0);
        pose = new Pose(
            v.pan == null ? pose.pan : relative ? pose.pan + v.pan : v.pan,
            v.tilt == null ? pose.tilt : relative ? pose.tilt + v.tilt : v.tilt,
            v.zoom == null ? pose.zoom : relative ? pose.zoom + v.zoom : v.zoom).bounded();
        velocity = new Pose(0, 0, 0);
        return reply(operation, "");
    }

    private Reply continuous(Element op) {
        Vector v = vector(op, "Velocity", CONT_PT, CONT_Z, -1);
        Duration timeout;
        try {
            String raw = value(op, PTZ, "Timeout").strip();
            timeout = raw.isEmpty() ? Duration.ofSeconds(1) : Duration.parse(raw);
        } catch (java.time.format.DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid PTZ timeout");
        }
        if (timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("PTZ timeout must be between 1 ms and 30 seconds");
        lastMotion = System.nanoTime();
        motionEnd = lastMotion + timeout.toNanos();
        velocity = new Pose(v.pan == null ? 0 : v.pan, v.tilt == null ? 0 : v.tilt, v.zoom == null ? 0 : v.zoom);
        return reply("ContinuousMove", "");
    }

    private Reply stop(Element command) {
        Element panTilt = child(command, PTZ, "PanTilt");
        Element zoom = child(command, PTZ, "Zoom");
        boolean all = panTilt == null && zoom == null;
        boolean pt = all || panTilt != null && flag(panTilt.getTextContent());
        boolean z = all || zoom != null && flag(zoom.getTextContent());
        velocity = new Pose(pt ? 0 : velocity.pan, pt ? 0 : velocity.tilt, z ? 0 : velocity.zoom);
        return reply("Stop", "");
    }

    private String status() {
        return "<tptz:PTZStatus>" + position("tt:Position", pose) + "<tt:MoveStatus>"
            + element("tt:PanTilt", velocity.pan != 0 || velocity.tilt != 0 ? "MOVING" : "IDLE")
            + element("tt:Zoom", velocity.zoom != 0 ? "MOVING" : "IDLE")
            + "</tt:MoveStatus>" + element("tt:UtcTime", Instant.now().toString()) + "</tptz:PTZStatus>";
    }

    private String presets() {
        var out = new StringBuilder();
        presets.forEach((token, preset) -> out.append("<tptz:Preset token=\"").append(esc(token)).append("\">")
            .append(element("tt:Name", preset.name)).append(position("tt:PTZPosition", preset.pose)).append("</tptz:Preset>"));
        return out.toString();
    }

    private Reply setPreset(Element op) {
        String token = value(op, PTZ, "PresetToken").strip();
        String name = value(op, PTZ, "PresetName").strip();
        if (name.length() > 80 || name.chars().anyMatch(c -> c < 32)) throw new IllegalArgumentException("Invalid PTZ preset name");
        if (token.isEmpty()) {
            if (presets.size() >= MAX_PRESETS) return fault(409, "PTZ preset limit reached");
            token = "preset-" + UUID.randomUUID();
            if (name.isEmpty()) name = "Preset " + (presets.size() + 1);
        } else {
            Preset old = presets.get(token);
            if (old == null) return fault(400, "Unknown PTZ preset");
            if (name.isEmpty()) name = old.name;
        }
        presets.put(token, new Preset(name, pose));
        return reply("SetPreset", element("tptz:PresetToken", token));
    }

    private Reply gotoPreset(Element op) {
        Preset preset = presets.get(value(op, PTZ, "PresetToken").strip());
        if (preset == null) return fault(400, "Unknown PTZ preset");
        pose = preset.pose;
        velocity = new Pose(0, 0, 0);
        return reply("GotoPreset", "");
    }

    private Reply removePreset(Element op) {
        if (presets.remove(value(op, PTZ, "PresetToken").strip()) == null) return fault(400, "Unknown PTZ preset");
        return reply("RemovePreset", "");
    }

    static String configuration(String tag) {
        return "<" + tag + " token=\"" + CONFIG + "\"><tt:Name>Lab PTZ Head</tt:Name><tt:UseCount>2</tt:UseCount>"
            + element("tt:NodeToken", NODE) + element("tt:DefaultAbsolutePantTiltPositionSpace", ABS_PT)
            + element("tt:DefaultAbsoluteZoomPositionSpace", ABS_Z)
            + element("tt:DefaultRelativePanTiltTranslationSpace", REL_PT) + element("tt:DefaultRelativeZoomTranslationSpace", REL_Z)
            + element("tt:DefaultContinuousPanTiltVelocitySpace", CONT_PT) + element("tt:DefaultContinuousZoomVelocitySpace", CONT_Z)
            + "<tt:DefaultPTZTimeout>PT1S</tt:DefaultPTZTimeout></" + tag + ">";
    }

    private static String node(String tag) {
        return "<" + tag + " token=\"" + NODE + "\"><tt:Name>Lab PTZ Node</tt:Name>" + spaces("tt:SupportedPTZSpaces")
            + "<tt:MaximumNumberOfPresets>" + MAX_PRESETS + "</tt:MaximumNumberOfPresets>"
            + "<tt:HomeSupported>false</tt:HomeSupported></" + tag + ">";
    }

    private static String spaces(String tag) {
        return "<" + tag + ">" + range("AbsolutePanTiltPositionSpace", ABS_PT, -1, true)
            + range("AbsoluteZoomPositionSpace", ABS_Z, 0, false)
            + range("RelativePanTiltTranslationSpace", REL_PT, -1, true)
            + range("RelativeZoomTranslationSpace", REL_Z, -1, false)
            + range("ContinuousPanTiltVelocitySpace", CONT_PT, -1, true)
            + range("ContinuousZoomVelocitySpace", CONT_Z, -1, false) + "</" + tag + ">";
    }

    private static String range(String tag, String uri, int min, boolean axis2) {
        return "<tt:" + tag + ">" + element("tt:URI", uri)
            + "<tt:XRange><tt:Min>" + min + "</tt:Min><tt:Max>1</tt:Max></tt:XRange>"
            + (axis2 ? "<tt:YRange><tt:Min>-1</tt:Min><tt:Max>1</tt:Max></tt:YRange>" : "") + "</tt:" + tag + ">";
    }

    private static String position(String tag, Pose pose) {
        return "<" + tag + "><tt:PanTilt x=\"" + pose.pan + "\" y=\"" + pose.tilt + "\" space=\"" + ABS_PT
            + "\"/><tt:Zoom x=\"" + pose.zoom + "\" space=\"" + ABS_Z + "\"/></" + tag + ">";
    }

    private static Vector vector(Element op, String name, String ptSpace, String zSpace, double minZoom) {
        Element base = child(op, PTZ, name);
        Element pt = child(base, TYPES, "PanTilt");
        Element z = child(base, TYPES, "Zoom");
        if (pt == null && z == null) throw new IllegalArgumentException("PTZ vector is required");
        if (!space(pt, ptSpace) || !space(z, zSpace)) throw new IllegalArgumentException("Unsupported PTZ coordinate space");
        return new Vector(pt == null ? null : number(pt.getAttribute("x"), -1),
            pt == null ? null : number(pt.getAttribute("y"), -1), z == null ? null : number(z.getAttribute("x"), minZoom));
    }

    private static boolean space(Element element, String expected) {
        return element == null || element.getAttribute("space").isBlank() || expected.equals(element.getAttribute("space"));
    }

    private static double number(String value, double min) {
        try {
            double n = Double.parseDouble(value);
            if (Double.isFinite(n) && n >= min && n <= 1) return n;
        } catch (NumberFormatException ignored) {
            // All invalid values use one bounded validation fault.
        }
        throw new IllegalArgumentException("PTZ coordinate is outside the advertised range");
    }

    private static boolean flag(String value) {
        return switch (value.strip()) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> throw new IllegalArgumentException("Invalid PTZ stop flag");
        };
    }

    private static Reply reply(String name, String content) {
        return success("<tptz:" + name + "Response>" + content + "</tptz:" + name + "Response>");
    }

    private record Preset(String name, Pose pose) {}
    private record Vector(Double pan, Double tilt, Double zoom) {}
    private record Pose(double pan, double tilt, double zoom) {
        Pose bounded() { return new Pose(Math.max(-1, Math.min(1, pan)), Math.max(-1, Math.min(1, tilt)), Math.max(0, Math.min(1, zoom))); }
        Pose plus(Pose p) { return new Pose(pan + p.pan, tilt + p.tilt, zoom + p.zoom); }
        Pose times(double factor) { return new Pose(pan * factor, tilt * factor, zoom * factor); }
        boolean idle() { return pan == 0 && tilt == 0 && zoom == 0; }
    }
}
