package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.util.List;

/**
 * A device-owned PTZ model. Profile tokens are scoped to this camera.
 * Implementations serialize each command with other writers and reject stale heads.
 * Distinguish bad requests (IllegalArgumentException) from state conflicts
 * (IllegalStateException). Do not expose user data in exception messages.
 */
public interface PtzPort {
    enum Mode { ABSOLUTE, RELATIVE, CONTINUOUS }
    record Position(double pan, double tilt, double zoom) {}
    record Status(Position position, boolean panTiltMoving, boolean zoomMoving) {}
    record Preset(String token, String name, Position position) {}

    /** Stable, unique channel keys. Used for PTZ node and configuration tokens. */
    List<String> heads();
    default int maximumPresets() { return 32; }
    String head(String profile);
    Status status(String head);

    /** Missing axes are null. Timeouts apply only to the specified continuous axes. */
    void move(String head, Mode mode, Double pan, Double tilt, Double zoom, Duration timeout);
    void stop(String head, boolean panTilt, boolean zoom);
    List<Preset> presets(String head);

    /** Empty token allocates a new preset. A nonempty token must already exist. */
    String setPreset(String head, String token, String name);
    void gotoPreset(String head, String token);
    void removePreset(String head, String token);
}
