import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Open-loop load generator. Each client issues requests as a Poisson process whose rate
 * follows a piecewise-constant schedule, independently of how fast responses come back,
 * so overload shows up as growing latency and failures instead of being hidden by the
 * generator slowing down (coordinated omission). Latency is measured from the scheduled
 * send time.
 *
 * <p>Plan file format, one directive per line:
 * <pre>
 * target   http://127.0.0.1:18080/api/work
 * duration 120
 * timeout  6000
 * client   alice  eng_KEY  0-30@100  30-90@250  90-120@100
 * action   40     http://127.0.0.1:19101/_control?workers=3
 * </pre>
 * Output CSV columns: t_ms (scheduled, from start), client, status (0 = no response),
 * latency_ms, forwarded (1 if a backend served it, per the X-Engine-Backend header).
 *
 * <pre>java LoadGen.java plan.txt out.csv</pre>
 */
public final class LoadGen {

    record Segment(double from, double to, double rate) { }

    record Client(String name, String key, List<Segment> segments) {
        double rateAt(double t) {
            for (Segment s : segments) {
                if (t >= s.from && t < s.to) {
                    return s.rate;
                }
            }
            return 0;
        }

        /** Start of the next segment with traffic after t, or +inf. */
        double nextActive(double t) {
            double best = Double.POSITIVE_INFINITY;
            for (Segment s : segments) {
                if (s.rate > 0 && s.to > t) {
                    best = Math.min(best, Math.max(s.from, t));
                }
            }
            return best;
        }
    }

    record Action(double at, String url) { }

    record Result(long tMs, String client, int status, double latencyMs, boolean forwarded) { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("usage: LoadGen plan.txt out.csv");
            System.exit(2);
        }
        String target = null;
        double duration = 60;
        long timeoutMs = 6000;
        List<Client> clients = new ArrayList<>();
        List<Action> actions = new ArrayList<>();
        for (String raw : Files.readAllLines(Path.of(args[0]))) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] p = line.split("\\s+");
            switch (p[0]) {
                case "target" -> target = p[1];
                case "duration" -> duration = Double.parseDouble(p[1]);
                case "timeout" -> timeoutMs = Long.parseLong(p[1]);
                case "action" -> actions.add(new Action(Double.parseDouble(p[1]), p[2]));
                case "client" -> {
                    List<Segment> segs = new ArrayList<>();
                    for (int i = 3; i < p.length; i++) {
                        String[] fr = p[i].split("@");
                        String[] range = fr[0].split("-");
                        segs.add(new Segment(Double.parseDouble(range[0]), Double.parseDouble(range[1]),
                                Double.parseDouble(fr[1])));
                    }
                    clients.add(new Client(p[1], p[2], segs));
                }
                default -> throw new IllegalArgumentException("unknown directive: " + p[0]);
            }
        }
        if (target == null) {
            throw new IllegalArgumentException("plan has no target");
        }

        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .executor(io)
                .build();
        ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();

        long startNanos = System.nanoTime() + 200_000_000L;
        long startEpoch = System.currentTimeMillis() + 200;
        System.out.println("START " + startEpoch);

        final String url = target;
        final long timeout = timeoutMs;
        final double total = duration;
        List<Thread> generators = new ArrayList<>();
        for (Client c : clients) {
            generators.add(Thread.ofPlatform().name("gen-" + c.name()).start(() ->
                    generate(c, url, timeout, total, startNanos, http, workers, results)));
        }
        Thread actionThread = Thread.ofPlatform().name("actions").start(() -> {
            for (Action a : actions.stream().sorted((x, y) -> Double.compare(x.at, y.at)).toList()) {
                sleepUntil(startNanos + (long) (a.at * 1e9));
                try {
                    http.send(HttpRequest.newBuilder(URI.create(a.url)).timeout(Duration.ofSeconds(5)).build(),
                            HttpResponse.BodyHandlers.discarding());
                    System.out.printf("action @%.1fs %s%n", a.at, a.url);
                } catch (Exception e) {
                    System.out.printf("action @%.1fs failed: %s%n", a.at, e);
                }
            }
        });

        for (Thread t : generators) {
            t.join();
        }
        actionThread.join();
        workers.shutdown();
        workers.awaitTermination(timeoutMs + 5000, TimeUnit.MILLISECONDS);
        io.shutdown();

        try (BufferedWriter w = Files.newBufferedWriter(Path.of(args[1]))) {
            w.write("# start_epoch_ms=" + startEpoch + "\n");
            w.write("t_ms,client,status,latency_ms,forwarded\n");
            for (Result r : results) {
                w.write(r.tMs + "," + r.client + "," + r.status + "," + String.format("%.3f", r.latencyMs) + ","
                        + (r.forwarded ? 1 : 0) + "\n");
            }
        }
        System.out.println("DONE " + results.size() + " requests");
    }

    private static void generate(Client c, String url, long timeoutMs, double duration, long startNanos,
                                 HttpClient http, ExecutorService workers, ConcurrentLinkedQueue<Result> results) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double t = 0;
        while (true) {
            double rate = c.rateAt(t);
            if (rate <= 0) {
                t = c.nextActive(t + 1e-9);
                if (t >= duration) {
                    return;
                }
                continue;
            }
            double next = t + (-Math.log(1.0 - rnd.nextDouble()) / rate);
            // Re-evaluate at segment boundaries so rate changes take effect promptly.
            double boundary = nextBoundary(c, t);
            if (next >= boundary) {
                t = boundary;
                continue;
            }
            t = next;
            if (t >= duration) {
                return;
            }
            long scheduled = startNanos + (long) (t * 1e9);
            sleepUntil(scheduled);
            final long tMs = (long) (t * 1000);
            workers.submit(() -> send(c, url, timeoutMs, scheduled, tMs, http, results));
        }
    }

    private static double nextBoundary(Client c, double t) {
        double best = Double.POSITIVE_INFINITY;
        for (Segment s : c.segments()) {
            if (s.from() > t) {
                best = Math.min(best, s.from());
            }
            if (s.to() > t) {
                best = Math.min(best, s.to());
            }
        }
        return best;
    }

    private static void send(Client c, String url, long timeoutMs, long scheduledNanos, long tMs, HttpClient http,
                             ConcurrentLinkedQueue<Result> results) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("X-Api-Key", c.key())
                .GET().build();
        int status = 0;
        boolean forwarded = false;
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            status = response.statusCode();
            forwarded = response.headers().firstValue("X-Engine-Backend").isPresent();
        } catch (Exception e) {
            // timeout or connection failure: status 0
        }
        double latency = (System.nanoTime() - scheduledNanos) / 1e6;
        results.add(new Result(tMs, c.name(), status, latency, forwarded));
    }

    private static void sleepUntil(long deadlineNanos) {
        long remaining;
        while ((remaining = deadlineNanos - System.nanoTime()) > 0) {
            if (remaining > 2_000_000) {
                LockSupport.parkNanos(remaining - 1_000_000);
            } else {
                Thread.onSpinWait();
            }
        }
    }
}
