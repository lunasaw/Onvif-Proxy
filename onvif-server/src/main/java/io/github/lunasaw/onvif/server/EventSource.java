package io.github.lunasaw.onvif.server;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** A bounded projection of device properties, not a second device state machine. */
public interface EventSource {
    enum Topic {
        MOTION("RuleEngine/CellMotionDetector/Motion", "IsMotion"),
        TAMPER("VideoSource/Tamper", "IsTamper"),
        VIDEO_LOSS("VideoSource/SignalLoss", "IsSignalLost"),
        STORAGE("Device/Hardware/StorageFailure", "StorageFailure");
        final String path;
        final String field;
        Topic(String path, String field) { this.path = path; this.field = field; }
    }

    /** A source token and topic identify a property. One event ID links start and recovery. */
    record State(String source, Topic topic, boolean active, Instant time, String eventId) {
        public State {
            if (source == null || !source.matches("[A-Za-z0-9_.-]{1,80}")
                    || eventId == null || !eventId.matches("[A-Za-z0-9_.-]{0,128}"))
                throw new IllegalArgumentException("Invalid event source or event identifier");
            Objects.requireNonNull(topic);
            Objects.requireNonNull(time);
        }
    }

    /**
     * Publish a first complete snapshot before returning, then a complete snapshot
     * for each change, in order. Limit 512 distinct source/topic pairs per camera.
     * Return a function that detaches this listener when the server stops.
     */
    Runnable attach(Consumer<List<State>> listener);
}
