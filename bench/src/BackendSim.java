import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A service with finite capacity, used as the upstream in experiments.
 *
 * <p>The service has {@code workers} parallel slots and a FIFO wait queue. Each request
 * holds a slot for a Gamma-distributed service time with mean {@code serviceMs}, so the
 * service sustains about {@code workers * 1000 / serviceMs} requests per second. Above that
 * rate the queue grows and latency rises, as in a thread-pool server; once the queue holds
 * {@code maxQueue} requests, further ones are refused with 503.
 *
 * <p>Capacity, service time, error rate and outage can be changed while running:
 * {@code GET /_control?workers=8&serviceMs=40&errorRate=0.1&down=false}.
 *
 * <pre>java BackendSim.java --port 19101 --workers 8 --service-ms 40 [--max-queue 2000] [--shape 4] [--host 0.0.0.0]</pre>
 */
public final class BackendSim {

    /** Counting gate whose number of permits can change at runtime. */
    static final class Gate {
        private final ReentrantLock lock = new ReentrantLock(true);
        private final Condition free = lock.newCondition();
        private int capacity;
        private int inUse;
        private int waiting;

        Gate(int capacity) {
            this.capacity = capacity;
        }

        boolean enter(int maxQueue) {
            lock.lock();
            try {
                if (inUse >= capacity) {
                    if (waiting >= maxQueue) {
                        return false;
                    }
                    waiting++;
                    try {
                        while (inUse >= capacity) {
                            free.awaitUninterruptibly();
                        }
                    } finally {
                        waiting--;
                    }
                }
                inUse++;
                return true;
            } finally {
                lock.unlock();
            }
        }

        void exit() {
            lock.lock();
            try {
                inUse--;
                free.signal();
            } finally {
                lock.unlock();
            }
        }

        void setCapacity(int c) {
            lock.lock();
            try {
                capacity = Math.max(1, c);
                free.signalAll();
            } finally {
                lock.unlock();
            }
        }

        int[] stats() {
            lock.lock();
            try {
                return new int[] {capacity, inUse, waiting};
            } finally {
                lock.unlock();
            }
        }
    }

    private static volatile double serviceMs;
    private static volatile double errorRate;
    private static volatile boolean down;
    private static int shape;
    private static int maxQueue;
    private static String name;
    private static Gate gate;
    private static final AtomicLong served = new AtomicLong();
    private static final AtomicLong refused = new AtomicLong();
    private static final AtomicLong failed = new AtomicLong();

    public static void main(String[] args) throws IOException {
        Map<String, String> opts = parse(args);
        int port = Integer.parseInt(opts.getOrDefault("port", "19101"));
        int workers = Integer.parseInt(opts.getOrDefault("workers", "8"));
        serviceMs = Double.parseDouble(opts.getOrDefault("service-ms", "40"));
        maxQueue = Integer.parseInt(opts.getOrDefault("max-queue", "2000"));
        shape = Integer.parseInt(opts.getOrDefault("shape", "4"));
        name = opts.getOrDefault("name", "sim-" + port);
        gate = new Gate(workers);

        String host = opts.getOrDefault("host", "127.0.0.1");
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 4096);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/_control", BackendSim::control);
        server.createContext("/_stats", BackendSim::stats);
        server.createContext("/", BackendSim::serve);
        server.start();
        System.out.printf("%s listening on %d (workers=%d, service=%.1fms, capacity~%.0f rps)%n",
                name, port, workers, serviceMs, workers * 1000 / serviceMs);
    }

    private static void serve(HttpExchange ex) throws IOException {
        try (ex) {
            ex.getRequestBody().readAllBytes();
            if (down) {
                respond(ex, 503, "{\"error\":\"down\"}");
                return;
            }
            if (!gate.enter(maxQueue)) {
                refused.incrementAndGet();
                respond(ex, 503, "{\"error\":\"queue full\"}");
                return;
            }
            try {
                sleepMillis(serviceTime());
            } finally {
                gate.exit();
            }
            if (errorRate > 0 && ThreadLocalRandom.current().nextDouble() < errorRate) {
                failed.incrementAndGet();
                respond(ex, 500, "{\"error\":\"injected\"}");
                return;
            }
            served.incrementAndGet();
            // Echo what the gateway forwarded, so tests can check credential stripping and identity headers.
            String client = ex.getRequestHeaders().getFirst("X-Engine-Client");
            boolean sawKey = ex.getRequestHeaders().containsKey("X-Api-Key");
            respond(ex, 200, "{\"server\":\"" + name + "\",\"path\":\"" + ex.getRequestURI().getPath()
                    + "\",\"client\":" + (client == null ? "null" : "\"" + client.replace("\"", "") + "\"")
                    + ",\"sawApiKey\":" + sawKey + "}");
        }
    }

    /** Gamma(shape, mean/shape) service time: mean serviceMs, coefficient of variation 1/sqrt(shape). */
    private static double serviceTime() {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double sum = 0;
        for (int i = 0; i < shape; i++) {
            sum += -Math.log(1.0 - rnd.nextDouble());
        }
        return serviceMs * sum / shape;
    }

    private static void sleepMillis(double ms) {
        long deadline = System.nanoTime() + (long) (ms * 1_000_000);
        try {
            long remaining;
            while ((remaining = deadline - System.nanoTime()) > 0) {
                Thread.sleep(Duration.ofNanos(remaining));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void control(HttpExchange ex) throws IOException {
        try (ex) {
            Map<String, String> q = query(ex.getRequestURI());
            if (q.containsKey("workers")) {
                gate.setCapacity(Integer.parseInt(q.get("workers")));
            }
            if (q.containsKey("serviceMs")) {
                serviceMs = Double.parseDouble(q.get("serviceMs"));
            }
            if (q.containsKey("errorRate")) {
                errorRate = Double.parseDouble(q.get("errorRate"));
            }
            if (q.containsKey("down")) {
                down = Boolean.parseBoolean(q.get("down"));
            }
            System.out.printf("%s control: %s%n", name, q);
            stats(ex);
        }
    }

    private static void stats(HttpExchange ex) throws IOException {
        int[] s = gate.stats();
        respond(ex, 200, String.format(
                "{\"name\":\"%s\",\"workers\":%d,\"busy\":%d,\"queued\":%d,\"serviceMs\":%.2f,\"errorRate\":%.3f,"
                        + "\"down\":%b,\"served\":%d,\"refused\":%d,\"failed\":%d}",
                name, s[0], s[1], s[2], serviceMs, errorRate, down, served.get(), refused.get(), failed.get()));
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("X-Sim", name);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> q = new HashMap<>();
        String raw = uri.getRawQuery();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int i = pair.indexOf('=');
                if (i > 0) {
                    q.put(pair.substring(0, i), pair.substring(i + 1));
                }
            }
        }
        return q;
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> opts = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            opts.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        return opts;
    }
}
