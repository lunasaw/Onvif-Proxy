package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.time.Instant;
import java.util.stream.Collectors;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Wire validation for the default head or an optional device-owned model. */
final class OnvifPtz {
    private static final String CONFIG = "ptz-head";
    private static final String NODE = "lab-ptz-node";
    private static final String SPACE = "http://www.onvif.org/ver10/tptz/";
    private static final String ABS_PT = SPACE + "PanTiltSpaces/PositionGenericSpace";
    private static final String ABS_Z = SPACE + "ZoomSpaces/PositionGenericSpace";
    private static final String REL_PT = SPACE + "PanTiltSpaces/TranslationGenericSpace";
    private static final String REL_Z = SPACE + "ZoomSpaces/TranslationGenericSpace";
    private static final String CONT_PT = SPACE + "PanTiltSpaces/VelocityGenericSpace";
    private static final String CONT_Z = SPACE + "ZoomSpaces/VelocityGenericSpace";

    private final PtzPort port;

    OnvifPtz() { this(null); }
    OnvifPtz(PtzPort port) { this.port = port == null ? new LocalPtz() : port; }

    private static String configurationToken(String head) { return head.isEmpty() ? CONFIG : "ptz-" + head; }
    private static String nodeToken(String head) { return head.isEmpty() ? NODE : "node-" + head; }

    private String resolve(String token, boolean node) {
        return port.heads().stream()
            .filter(id -> token.equals(node ? nodeToken(id) : configurationToken(id)))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown PTZ token"));
    }

    synchronized Reply dispatch(Element command) {
        if (command == null || !PTZ.equals(command.getNamespaceURI())) return fault(400, "Invalid PTZ request");
        String op = command.getLocalName();
        try {
            String cfg = "tptz:PTZConfiguration";
            return switch (op) {
                case "GetServiceCapabilities" -> reply(op, "<tptz:Capabilities MoveStatus=\"true\" StatusPosition=\"true\"/>");
                case "GetConfigurations" -> reply(op, port.heads().stream()
                    .map(head -> configuration(cfg, head)).collect(Collectors.joining()));
                case "GetConfiguration" -> reply(op, configuration(cfg, resolve(value(command, PTZ, "PTZConfigurationToken"), false)));
                case "GetConfigurationOptions" -> {
                    resolve(value(command, PTZ, "ConfigurationToken"), false);
                    yield reply(op, "<tptz:PTZConfigurationOptions>" + spaces("tt:Spaces")
                        + "<tt:PTZTimeout><tt:Min>PT0.001S</tt:Min><tt:Max>PT30S</tt:Max></tt:PTZTimeout>"
                        + "</tptz:PTZConfigurationOptions>");
                }
                case "GetNodes" -> reply(op, port.heads().stream().map(this::node).collect(Collectors.joining()));
                case "GetNode" -> reply(op, node(resolve(value(command, PTZ, "NodeToken"), true)));
                default -> control(op, command, port.head(value(command, PTZ, "ProfileToken")));
            };
        } catch (IllegalArgumentException invalid) {
            return fault(400, "Invalid PTZ parameter or unknown token");
        } catch (IllegalStateException blocked) {
            return fault(409, "PTZ operation not allowed in current state");
        }
    }

    private Reply control(String op, Element command, String head) {
        String token = value(command, PTZ, "PresetToken").strip();
        switch (op) {
            case "GetStatus" -> {
                var state = port.status(head);
                return reply(op, "<tptz:PTZStatus>" + position("tt:Position", state.position()) + "<tt:MoveStatus>"
                    + element("tt:PanTilt", state.panTiltMoving() ? "MOVING" : "IDLE")
                    + element("tt:Zoom", state.zoomMoving() ? "MOVING" : "IDLE")
                    + "</tt:MoveStatus>" + element("tt:UtcTime", Instant.now().toString()) + "</tptz:PTZStatus>");
            }
            case "AbsoluteMove" -> move(command, head, PtzPort.Mode.ABSOLUTE, "Position", ABS_PT, ABS_Z, Duration.ZERO);
            case "RelativeMove" -> move(command, head, PtzPort.Mode.RELATIVE, "Translation", REL_PT, REL_Z, Duration.ZERO);
            case "ContinuousMove" -> move(command, head, PtzPort.Mode.CONTINUOUS, "Velocity", CONT_PT, CONT_Z, timeout(command));
            case "Stop" -> {
                Element panTilt = child(command, PTZ, "PanTilt");
                Element zoom = child(command, PTZ, "Zoom");
                boolean all = panTilt == null && zoom == null;
                port.stop(head, all || panTilt != null && flag(panTilt.getTextContent()),
                    all || zoom != null && flag(zoom.getTextContent()));
            }
            case "GetPresets" -> {
                var out = new StringBuilder();
                for (var p : port.presets(head))
                    out.append("<tptz:Preset token=\"").append(esc(p.token())).append("\">")
                        .append(element("tt:Name", p.name())).append(position("tt:PTZPosition", p.position())).append("</tptz:Preset>");
                return reply(op, out.toString());
            }
            case "SetPreset" -> {
                String name = value(command, PTZ, "PresetName").strip();
                if (name.length() > 80 || name.chars().anyMatch(c -> c < 32)) return fault(400, "Invalid PTZ preset name");
                return reply(op, element("tptz:PresetToken", port.setPreset(head, token, name)));
            }
            case "GotoPreset" -> port.gotoPreset(head, token);
            case "RemovePreset" -> port.removePreset(head, token);
            default -> { return fault(400, "Operation not supported by this PTZ lab"); }
        }
        return reply(op, "");
    }

    private void move(Element command, String head, PtzPort.Mode mode, String key,
                      String ptSpace, String zoomSpace, Duration timeout) {
        var v = vector(command, key, ptSpace, zoomSpace, mode == PtzPort.Mode.ABSOLUTE ? 0 : -1);
        port.move(head, mode, v.pan, v.tilt, v.zoom, timeout);
    }

    private static Duration timeout(Element command) {
        String raw = value(command, PTZ, "Timeout").strip();
        try {
            Duration timeout = raw.isEmpty() ? Duration.ofSeconds(1) : Duration.parse(raw);
            if (timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(Duration.ofSeconds(30)) > 0)
                throw new IllegalArgumentException("Invalid PTZ timeout");
            return timeout;
        } catch (java.time.format.DateTimeParseException | ArithmeticException ex) {
            throw new IllegalArgumentException("Invalid PTZ timeout");
        }
    }

    static String configuration(String tag) { return configuration(tag, ""); }

    static String configuration(String tag, String head) {
        return "<" + tag + " token=\"" + esc(configurationToken(head)) + "\"><tt:Name>Lab PTZ Head</tt:Name><tt:UseCount>2</tt:UseCount>"
            + element("tt:NodeToken", nodeToken(head)) + element("tt:DefaultAbsolutePantTiltPositionSpace", ABS_PT)
            + element("tt:DefaultAbsoluteZoomPositionSpace", ABS_Z)
            + element("tt:DefaultRelativePanTiltTranslationSpace", REL_PT) + element("tt:DefaultRelativeZoomTranslationSpace", REL_Z)
            + element("tt:DefaultContinuousPanTiltVelocitySpace", CONT_PT) + element("tt:DefaultContinuousZoomVelocitySpace", CONT_Z)
            + "<tt:DefaultPTZTimeout>PT1S</tt:DefaultPTZTimeout></" + tag + ">";
    }

    private String node(String head) {
        String tag = "tptz:PTZNode";
        return "<" + tag + " token=\"" + esc(nodeToken(head)) + "\"><tt:Name>Lab PTZ Node</tt:Name>" + spaces("tt:SupportedPTZSpaces")
            + "<tt:MaximumNumberOfPresets>" + port.maximumPresets() + "</tt:MaximumNumberOfPresets>"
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

    private static String position(String tag, PtzPort.Position pose) {
        return "<" + tag + "><tt:PanTilt x=\"" + pose.pan() + "\" y=\"" + pose.tilt() + "\" space=\"" + ABS_PT
            + "\"/><tt:Zoom x=\"" + pose.zoom() + "\" space=\"" + ABS_Z + "\"/></" + tag + ">";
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

    private record Vector(Double pan, Double tilt, Double zoom) {}
}
