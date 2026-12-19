package io.github.lunasaw.onvif.server;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.w3c.dom.Element;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** One opt-in, synthetic lab capture; never accepts a remote executable, input URI or file name. */
final class OnvifRecordingJob implements AutoCloseable {
    static final String TOKEN = "lab-record-job";
    static final String FINAL_NAME = "onvif-device-archive.mp4";
    record Archive(Instant start, Instant end) {}
    private final Path directory;
    private Process recorder;
    private Path staging;
    private Instant started;
    private Archive archive;
    private boolean failed;

    OnvifRecordingJob(Path directory) {
        this.directory = directory;
    }

    static void validateDirectory(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(directory)
                || Files.exists(directory.resolve(FINAL_NAME), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Managed recording requires a dedicated existing directory without an archive");
        }
    }

    synchronized Archive archive() {
        if (recorder != null && !recorder.isAlive()) finalizeRecording();
        return archive;
    }

    synchronized Reply dispatch(Element op) {
        archive();
        if (tag(op, RECORDING, "GetRecordingJobs")) {
            return success("<trc:GetRecordingJobsResponse><trc:JobItem>" + element("tt:JobToken", TOKEN)
                + jobConfig("tt:JobConfiguration") + "</trc:JobItem></trc:GetRecordingJobsResponse>");
        }
        if (!(tag(op, RECORDING, "GetRecordingJobConfiguration") || tag(op, RECORDING, "GetRecordingJobState")
                || tag(op, RECORDING, "SetRecordingJobMode"))) return null;
        if (!TOKEN.equals(value(op, RECORDING, "JobToken"))) return fault(400, "Unknown recording job token");
        if (tag(op, RECORDING, "GetRecordingJobState")) {
            String state = recorder != null && hasStarted() ? "Active"
                : failed ? "Error" : "Idle";
            return success("<trc:GetRecordingJobStateResponse><trc:State>" + element("tt:RecordingToken", OnvifReplay.TOKEN)
                + element("tt:State", state) + "</trc:State></trc:GetRecordingJobStateResponse>");
        }
        if (tag(op, RECORDING, "GetRecordingJobConfiguration")) {
            return success("<trc:GetRecordingJobConfigurationResponse>" + jobConfig("trc:JobConfiguration")
                + "</trc:GetRecordingJobConfigurationResponse>");
        }
        switch (value(op, RECORDING, "Mode")) {
            case "Active" -> {
                if (archive != null) return fault(400, "The lab permits one completed capture per instance");
                if (recorder == null && !start()) return fault(500, "Synthetic recorder could not start");
            }
            case "Idle" -> {
                if (recorder != null && !finalizeRecording()) return fault(500, "Recorder could not finalize media");
            }
            default -> { return fault(400, "Recording job mode must be Idle or Active"); }
        }
        return success("<trc:SetRecordingJobModeResponse/>");
    }

    static Reply dispatch(RecordingProvider provider, Element op) {
        if (!(tag(op, RECORDING, "GetRecordingJobs") || tag(op, RECORDING, "GetRecordingJobConfiguration")
                || tag(op, RECORDING, "GetRecordingJobState") || tag(op, RECORDING, "SetRecordingJobMode"))) return null;
        var jobs = java.util.List.copyOf(provider.jobs());
        if (jobs.size() > 256 || jobs.stream().map(RecordingProvider.Job::token).distinct().count() != jobs.size())
            return fault(500, "Invalid recording jobs");
        if (tag(op, RECORDING, "GetRecordingJobs")) {
            var body = new StringBuilder("<trc:GetRecordingJobsResponse>");
            for (var job : jobs) {
                body.append("<trc:JobItem>").append(element("tt:JobToken", job.token()))
                    .append(jobConfig("tt:JobConfiguration", job)).append("</trc:JobItem>");
            }
            return success(body.append("</trc:GetRecordingJobsResponse>").toString());
        }
        String token = value(op, RECORDING, "JobToken");
        var job = jobs.stream().filter(j -> j.token().equals(token)).findFirst().orElse(null);
        if (job == null) return fault(400, "Unknown recording job token");
        if (tag(op, RECORDING, "GetRecordingJobConfiguration")) {
            return success("<trc:GetRecordingJobConfigurationResponse>" + jobConfig("trc:JobConfiguration", job)
                + "</trc:GetRecordingJobConfigurationResponse>");
        }
        if (tag(op, RECORDING, "GetRecordingJobState")) {
            return success("<trc:GetRecordingJobStateResponse><trc:State>"
                + element("tt:RecordingToken", job.recordingToken()) + element("tt:State", job.state().name())
                + "</trc:State></trc:GetRecordingJobStateResponse>");
        }
        String mode = value(op, RECORDING, "Mode");
        if (!"Active".equals(mode) && !"Idle".equals(mode)) return fault(400, "Invalid recording job mode");
        provider.setMode(job, "Active".equals(mode));
        return success("<trc:SetRecordingJobModeResponse/>");
    }

    private static String jobConfig(String name, RecordingProvider.Job job) {
        return "<" + name + ">" + element("tt:RecordingToken", job.recordingToken())
            + element("tt:Mode", job.enabled() ? "Active" : "Idle") + "<tt:Priority>0</tt:Priority></" + name + ">";
    }

    private String jobConfig(String name) {
        return "<" + name + ">" + element("tt:RecordingToken", OnvifReplay.TOKEN)
            + element("tt:Mode", recorder != null ? "Active" : "Idle")
            + "<tt:Priority>0</tt:Priority></" + name + ">";
    }

    private boolean hasStarted() {
        try { return Files.size(staging) > 0; } catch (IOException unavailable) { return false; }
    }

    private boolean start() {
        try {
            staging = Files.createTempFile(directory, ".recording-", ".mp4");
            recorder = new ProcessBuilder("ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-re",
                "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=12", "-t", "60", "-an",
                "-c:v", "libx264", "-threads", "1", "-g", "12", "-tune", "zerolatency",
                "-movflags", "+faststart", "-f", "mp4", staging.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            started = Instant.now();
            failed = false;
            return true;
        } catch (IOException error) {
            failed = true;
            deleteStaging();
            return false;
        }
    }

    private boolean finalizeRecording() {
        try {
            if (recorder.isAlive()) {
                var stdin = recorder.getOutputStream();
                try {
                    stdin.write("q\n".getBytes(StandardCharsets.US_ASCII));
                    stdin.flush();
                } catch (IOException closed) {
                    // Recorder may have exited naturally at its duration cap.
                }
            }
            if (!recorder.waitFor(5, TimeUnit.SECONDS) || recorder.exitValue() != 0) return false;
            long durationNanos = probeDuration();
            if (durationNanos <= 0) return false;
            Files.move(staging, directory.resolve(FINAL_NAME), StandardCopyOption.ATOMIC_MOVE);
            archive = new Archive(started, started.plusNanos(durationNanos));
            failed = false;
            return true;
        } catch (IOException | NumberFormatException | ArithmeticException error) {
            return false;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (recorder.isAlive()) recorder.destroyForcibly();
            recorder = null;
            if (archive == null) failed = true;
            deleteStaging();
        }
    }

    private long probeDuration() throws IOException, InterruptedException {
        var ffprobe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
            "stream=duration", "-of", "default=noprint_wrappers=1:nokey=1", staging.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!ffprobe.waitFor(3, TimeUnit.SECONDS) || ffprobe.exitValue() != 0) return 0;
            var duration = new String(ffprobe.getInputStream().readNBytes(64), StandardCharsets.US_ASCII).strip();
            return new BigDecimal(duration).movePointRight(9).longValueExact();
        } finally {
            if (ffprobe.isAlive()) ffprobe.destroyForcibly();
        }
    }

    private void deleteStaging() {
        if (staging == null) return;
        try { Files.deleteIfExists(staging); } catch (IOException ignored) { /* Keep error visible through job state. */ }
        staging = null;
    }

    @Override public synchronized void close() {
        if (recorder != null) {
            // A process shutdown is not a successful operator stop; do not publish an incomplete file.
            recorder.destroyForcibly();
            recorder = null;
            deleteStaging();
        }
    }
}
