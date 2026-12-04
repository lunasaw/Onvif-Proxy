import io.github.lunasaw.onvif.client.OnvifClient;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;

/** Benchmarks the same Client/JDK HTTP session against an isolated simulator. */
public final class HotPath {
    public static void main(String[] args) throws Exception {
        var client = new OnvifClient();
        var credentials = new OnvifClient.Credentials(System.getenv("ONVIF_USERNAME"), System.getenv("ONVIF_PASSWORD"));
        var session = client.open(URI.create(args[0]),credentials);
        int warmup = 10, measured = Integer.parseInt(args[1]);
        for (int i = 0; i < warmup; i++) session.resolve("main",credentials);
        long[] elapsed = new long[measured];
        for (int i = 0; i < measured; i++) {
            var started = System.nanoTime();
            String token = i % 2 == 0 ? "main" : "sub";
            URI uri = session.resolve(token, credentials);
            if (!uri.getPath().endsWith("/" + token)) throw new AssertionError("Incorrect profile mapping");
            elapsed[i] = System.nanoTime() - started;
        }
        Arrays.sort(elapsed);
        System.out.printf(Locale.ROOT, "{\"warmup\":%d,\"samples\":%d,\"p50Millis\":%.3f,\"p95Millis\":%.3f}%n",
            warmup, measured, elapsed[(measured-1)/2] / 1e6, elapsed[(int)Math.ceil(measured * .95)-1] / 1e6);
    }
}
