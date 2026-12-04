import io.github.lunasaw.onvif.client.OnvifClient;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.lang.management.ManagementFactory;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated loopback load generator: one shared Client and one shared camera session. */
public final class LoadProbe {
    public static void main(String[] args) throws Exception {
        int workers = Integer.parseInt(args[1]), samples = Integer.parseInt(args[2]);
        if (workers < 1 || workers > 32 || samples < workers || samples > 4000) throw new IllegalArgumentException("bounded lab load");
        var auth = new OnvifClient.Credentials(System.getenv("ONVIF_USERNAME"),System.getenv("ONVIF_PASSWORD"));
        var client = new OnvifClient();
        var session = client.open(URI.create(args[0]), auth);
        int warmup = 20;
        for (int i=0;i<warmup;i++) session.resolve(i%2==0?"main":"sub",auth);
        long[] nanos = new long[samples];
        var failures = new AtomicInteger();
        var index = new AtomicInteger();
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(workers);
        var pool = Executors.newFixedThreadPool(workers);
        long elapsed;
        try {
            for (int i=0;i<workers;i++) pool.execute(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int n=index.getAndIncrement(); n<samples; n=index.getAndIncrement()) {
                        long begin = System.nanoTime();
                        String token = n%2==0 ? "main" : "sub";
                        try {
                            if (!session.resolve(token,auth).getPath().endsWith("/"+token)) failures.incrementAndGet();
                        } catch (Exception error) {
                            failures.incrementAndGet();
                        } finally {
                            nanos[n]=System.nanoTime()-begin;
                        }
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            ready.await();
            long begin = System.nanoTime();
            start.countDown();
            done.await();
            elapsed = System.nanoTime()-begin;
        } finally {
            pool.shutdownNow();
        }
        Arrays.sort(nanos);
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        System.out.printf(Locale.ROOT, """
            {"concurrency":%d,"samples":%d,"warmup":%d,"successes":%d,"failures":%d,"throughputRps":%.2f,"p50Ms":%.3f,"p95Ms":%.3f,"p99Ms":%.3f,"maxMs":%.3f,"clientHeapUsedAtFinishBytes":%d,"clientHeapCommittedAtFinishBytes":%d}
            """,workers,samples,warmup,samples-failures.get(),failures.get(), (samples-failures.get())/(elapsed/1e9),
            percentile(nanos,.5),percentile(nanos,.95),percentile(nanos,.99),percentile(nanos,1),heap.getUsed(),heap.getCommitted());
    }

    private static double percentile(long[] values,double rank) {
        return values[(int)Math.ceil(rank * values.length)-1]/1e6;
    }
}
