package io.github.lunasaw.onvif.server;

import java.net.URI;
import java.util.List;

/** Stable profile identity, fresh settings per read. Writes are partial and must be atomic in the provider. */
public interface MediaProvider {
    record Profile(String token, String source, String encoding, int width, int height, int fps, int bitrate) {
        public Profile {
            if (!token.matches("[A-Za-z0-9_.-]{1,64}") || !source.matches("[A-Za-z0-9_.-]{1,64}")
                    || !List.of("H264", "H265").contains(encoding) || width <= 0 || height <= 0 || fps <= 0
                    || bitrate < 64 || bitrate > 2048) throw new IllegalArgumentException();
        }
    }
    record Image(int brightness, int contrast, int saturation) {}
    List<Profile> profiles();
    void bitrate(String token, int kbps);
    Image image(String source);
    void image(String source, Integer brightness, Integer contrast, Integer saturation);
    URI stream(String token);
    byte[] jpeg(String token);
}
