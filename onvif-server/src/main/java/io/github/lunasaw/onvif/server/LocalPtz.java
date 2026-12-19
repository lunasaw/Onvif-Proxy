package io.github.lunasaw.onvif.server;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** One head for the built-in fixture. OnvifPtz serializes access. */
final class LocalPtz implements PtzPort {
    private final Map<String, Preset> presets = new LinkedHashMap<>();
    private final double[] position = new double[3];
    private final double[] speed = new double[3];
    private final long[] deadline = new long[3];
    private final LongSupplier clock;
    private long last;

    LocalPtz() { this(System::nanoTime); }
    LocalPtz(LongSupplier clock) { this.clock = clock; }

    @Override public List<String> heads() { return List.of(""); }

    @Override public String head(String profile) {
        if (!"main".equals(profile) && !"sub".equals(profile))
            throw new IllegalArgumentException("Unknown media profile");
        return "";
    }

    private void integrate(long now) {
        for (int i = 0; i < 3; i++) {
            if (speed[i] == 0) continue;
            long elapsed = Math.max(0, Math.min(now - last, deadline[i] - last));
            position[i] = clamp(i, position[i] + speed[i] * (elapsed / 1_000_000_000d));
            if (now - deadline[i] >= 0 || speed[i] > 0 && position[i] == 1
                    || speed[i] < 0 && position[i] == minimum(i)) speed[i] = 0;
        }
        last = now;
    }

    private static double minimum(int axis) { return axis == 2 ? 0 : -1; }
    private static double clamp(int axis, double value) { return Math.max(minimum(axis), Math.min(1, value)); }

    @Override public Status status(String head) {
        integrate(clock.getAsLong());
        return new Status(new Position(position[0], position[1], position[2]), speed[0] != 0 || speed[1] != 0, speed[2] != 0);
    }

    @Override public void move(String head, Mode mode, Double pan, Double tilt, Double zoom, Duration timeout) {
        long now = clock.getAsLong();
        integrate(now);
        Double[] update = {pan, tilt, zoom};
        for (int i = 0; i < 3; i++) {
            if (update[i] == null) continue;
            if (mode == Mode.CONTINUOUS) {
                speed[i] = update[i];
                deadline[i] = now + timeout.toNanos();
            } else {
                speed[i] = 0;
                position[i] = clamp(i, update[i] + (mode == Mode.RELATIVE ? position[i] : 0));
            }
        }
    }

    @Override public void stop(String head, boolean panTilt, boolean zoom) {
        integrate(clock.getAsLong());
        if (panTilt) speed[0] = speed[1] = 0;
        if (zoom) speed[2] = 0;
    }

    @Override public List<Preset> presets(String head) { return List.copyOf(presets.values()); }

    private Preset requirePreset(String token) {
        var preset = presets.get(token);
        if (preset == null) throw new IllegalArgumentException("Unknown PTZ preset");
        return preset;
    }

    @Override public String setPreset(String head, String token, String name) {
        Status state = status(head);
        if (state.panTiltMoving() || state.zoomMoving()) throw new IllegalStateException("PTZ moving");
        if (token.isEmpty()) {
            if (presets.size() >= 32) throw new IllegalStateException("PTZ preset limit reached");
            token = "preset-" + UUID.randomUUID();
            if (name.isEmpty()) name = "Preset " + (presets.size() + 1);
        } else {
            Preset old = requirePreset(token);
            if (name.isEmpty()) name = old.name();
        }
        presets.put(token, new Preset(token, name, state.position()));
        return token;
    }

    @Override public void gotoPreset(String head, String token) {
        Position p = requirePreset(token).position();
        move(head, Mode.ABSOLUTE, p.pan(), p.tilt(), p.zoom(), Duration.ZERO);
    }

    @Override public void removePreset(String head, String token) {
        requirePreset(token);
        presets.remove(token);
    }
}
