package io.github.lunasaw.onvif.server;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Device-owned archive. A recording describes one contiguous, sealed time range, never a
 * staging file. Providers must recheck the supplied snapshot when resolving the replay URI.
 * Methods may run concurrently. The application owns and closes the underlying media device.
 */
public interface RecordingProvider {
    record Recording(String token, String trackToken, String sourceId, String name,
                     String content, Instant start, Instant end) {
        public Recording {
            identifier(token);
            identifier(trackToken);
            identifier(sourceId);
            identifier(name);
            identifier(content);
            if (!Objects.requireNonNull(start).isBefore(end)) throw new IllegalArgumentException("Invalid coverage");
        }
    }

    enum State { Idle, Active, PartiallyActive, Error }

    /** The recording token may be reserved before the first fragment has been sealed. */
    record Job(String token, String recordingToken, boolean enabled, State state) {
        public Job {
            identifier(token);
            identifier(recordingToken);
            Objects.requireNonNull(state);
        }
    }

    private static void identifier(String value) {
        if (value == null || value.isBlank() || value.length() > 128 || value.chars().anyMatch(c -> c < 32))
            throw new IllegalArgumentException("Invalid recording metadata");
    }

    List<Recording> recordings();
    URI replay(Recording recording);

    /** Optional. Exposed only when the host enables authentication. */
    default List<Job> jobs() { return List.of(); }

    /** Return only when the requested mode has been applied, or throw on conflict or failure. */
    default void setMode(Job job, boolean active) { throw new UnsupportedOperationException(); }
}
