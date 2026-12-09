import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * A small but real application server for the demo stack.
 *
 * <p>Every request does real CPU work (SHA-256 hashing, calibrated at start to take
 * {@code --work-ms} of CPU time) on one of {@code --workers} worker slots; requests that
 * find all workers busy wait in a queue, exactly like a thread-pool web server. Run it in
 * a container with a CPU limit and overload is real: the CPU saturates, the queue grows and
 * response times climb.
 *
 * <p>CPU and memory are read from the container's cgroup (what Docker itself reports),
 * falling back to JVM figures outside a container.
 *
 * <pre>
 *   GET /health    {"server","cpu","memory","queued","busy","workers",...}  (never queued)
 *   GET /metrics   Prometheus text format                                  (never queued)
 *   GET /control?stress=N&slow=MS&errors=P&workers=W&down=true|false&reset
 *                  faults: N CPU-burning threads, MS extra wait per request (slow disk),
 *                  error ratio P, W worker slots, a dead server (503 everywhere)
 *   GET /_control  the same (BackendSim's parameter names errorRate/workers/down also work)
 *   anything else  one unit of work, JSON reply
 * </pre>
 *
 * Usage: java AppServer.java --port 9000 --name server-1 --workers 8 --work-ms 12 --io-ms 5
 */
public class AppServer {

    static String name = "server";
    static int workers = 8;
    static double workMs = 12;
    static int ioMs = 5;
    static long itersPerMs;

    static Slots slots;
    static int configuredWorkers;
    static volatile boolean down = false;

    /** Worker slots whose number can change at run time (fault injection). */
    static final class Slots extends Semaphore {
        private int size;

        Slots(int n) {
            super(n, true);
            size = n;
        }

        synchronized void resize(int n) {
            if (n > size) {
                release(n - size);
            } else if (n < size) {
                reducePermits(size - n);
            }
            size = n;
        }

        synchronized int size() {
            return size;
        }
    }
    static final AtomicInteger busy = new AtomicInteger();
    static final AtomicInteger waiting = new AtomicInteger();
    static final Map<Integer, LongAdder> responses = new ConcurrentHashMap<>();
    static final LongAdder latencyMicros = new LongAdder();
    static final LongAdder latencyCount = new LongAdder();
    static volatile double errorRatio = 0;
    static volatile int slowMs = 0;
    static final List<Thread> stressThreads = new ArrayList<>();

    static final CpuMeter cpu = new CpuMeter();

    public static void main(String[] args) throws Exception {
        String host = "0.0.0.0";
        int port = 9000;
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--host" -> host = args[i + 1];
                case "--port" -> port = Integer.parseInt(args[i + 1]);
                case "--name" -> name = args[i + 1];
                case "--workers" -> workers = Integer.parseInt(args[i + 1]);
                case "--work-ms" -> workMs = Double.parseDouble(args[i + 1]);
                case "--io-ms" -> ioMs = Integer.parseInt(args[i + 1]);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        slots = new Slots(workers);
        configuredWorkers = workers;
        itersPerMs = calibrate();
        Thread meter = Thread.ofPlatform().daemon().start(cpu::run);
        meter.setName("cpu-meter");

        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 4096);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/health", AppServer::health);
        server.createContext("/metrics", AppServer::metrics);
        server.createContext("/control", AppServer::control);
        server.createContext("/_control", AppServer::control);   // names used by bench/src/BackendSim.java
        server.createContext("/", AppServer::work);
        server.start();
        System.out.printf("%s on %s:%d  workers=%d  work=%.1f ms CPU (%d hash rounds)  io=%d ms  cpus=%.2f%n",
                name, host, port, workers, workMs, (long) (workMs * itersPerMs), ioMs, cpu.limitCpus());
    }

    // ------------------------------------------------------------------ request handling

    static void work(HttpExchange ex) throws IOException {
        long start = System.nanoTime();
        if (down) {
            reply(ex, 503, "{\"error\":\"down\",\"server\":\"" + name + "\"}", start);
            return;
        }
        waiting.incrementAndGet();
        boolean acquired = false;
        try {
            slots.acquireUninterruptibly();
            acquired = true;
            waiting.decrementAndGet();
            busy.incrementAndGet();
            String digest = burn((long) (workMs * itersPerMs));
            if (ioMs + slowMs > 0) {
                Thread.sleep(ioMs + slowMs);   // e.g. a database call; slowMs simulates a slow disk
            }
            if (errorRatio > 0 && ThreadLocalRandom.current().nextDouble() < errorRatio) {
                reply(ex, 500, "{\"error\":\"internal\",\"server\":\"" + name + "\"}", start);
                return;
            }
            String client = ex.getRequestHeaders().getFirst("X-Engine-Client");
            reply(ex, 200, String.format(
                    "{\"server\":\"%s\",\"path\":\"%s\",\"client\":%s,\"sawApiKey\":%b,\"digest\":\"%s\"}",
                    name, ex.getRequestURI().getPath().replace("\"", ""),
                    client == null ? "null" : "\"" + client.replace("\"", "") + "\"",
                    ex.getRequestHeaders().containsKey("X-Api-Key"), digest.substring(0, 16)), start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reply(ex, 503, "{\"error\":\"interrupted\"}", start);
        } finally {
            if (acquired) {
                busy.decrementAndGet();
                slots.release();
            } else {
                waiting.decrementAndGet();
            }
        }
    }

    static void health(HttpExchange ex) throws IOException {
        reply(ex, down ? 503 : 200, String.format(
                "{\"server\":\"%s\",\"cpu\":%.4f,\"memory\":%.4f,\"queued\":%d,\"busy\":%d,\"workers\":%d,"
                        + "\"cpuLimit\":%.2f,\"stressThreads\":%d,\"errorRatio\":%.2f,\"slowMs\":%d}",
                name, cpu.utilisation(), memory(), waiting.get(), busy.get(), slots.size(), cpu.limitCpus(),
                stressThreads.size(), errorRatio, slowMs), -1);
    }

    static void metrics(HttpExchange ex) throws IOException {
        StringBuilder b = new StringBuilder();
        String l = "{server=\"" + name + "\"}";
        b.append("# HELP app_cpu_utilisation CPU used by this container as a fraction of its CPU limit\n")
                .append("# TYPE app_cpu_utilisation gauge\napp_cpu_utilisation").append(l).append(' ').append(cpu.utilisation()).append('\n');
        b.append("# HELP app_memory_utilisation Memory used by this container as a fraction of its limit\n")
                .append("# TYPE app_memory_utilisation gauge\napp_memory_utilisation").append(l).append(' ').append(memory()).append('\n');
        b.append("# TYPE app_queue_length gauge\napp_queue_length").append(l).append(' ').append(waiting.get()).append('\n');
        b.append("# TYPE app_busy_workers gauge\napp_busy_workers").append(l).append(' ').append(busy.get()).append('\n');
        b.append("# TYPE app_workers gauge\napp_workers").append(l).append(' ').append(slots.size()).append('\n');
        b.append("# TYPE app_stress_threads gauge\napp_stress_threads").append(l).append(' ').append(stressThreads.size()).append('\n');
        b.append("# TYPE app_responses_total counter\n");
        responses.forEach((code, n) -> b.append("app_responses_total{server=\"").append(name)
                .append("\",code=\"").append(code).append("\"} ").append(n.sum()).append('\n'));
        b.append("# TYPE app_response_seconds summary\n")
                .append("app_response_seconds_sum").append(l).append(' ').append(latencyMicros.sum() / 1e6).append('\n')
                .append("app_response_seconds_count").append(l).append(' ').append(latencyCount.sum()).append('\n');
        byte[] body = b.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    /** When set (hosted deployments), /control needs this value in the X-Control-Token header. */
    static final String CONTROL_TOKEN = System.getenv().getOrDefault("CONTROL_TOKEN", "");

    static synchronized void control(HttpExchange ex) throws IOException {
        if (!CONTROL_TOKEN.isEmpty() && !CONTROL_TOKEN.equals(ex.getRequestHeaders().getFirst("X-Control-Token"))) {
            byte[] body = "{\"error\":\"control token required\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(403, body.length);
            ex.getResponseBody().write(body);
            ex.close();
            return;
        }
        String q = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
        for (String kv : q.split("&")) {
            String[] p = kv.split("=", 2);
            switch (p[0]) {
                case "reset" -> { setStress(0); errorRatio = 0; slowMs = 0; down = false; slots.resize(configuredWorkers); }
                case "workers" -> slots.resize(Math.max(1, Math.min(256, Integer.parseInt(p[1]))));
                case "down" -> down = Boolean.parseBoolean(p[1]);
                case "errorRate" -> errorRatio = Math.max(0, Math.min(1, Double.parseDouble(p[1])));
                case "slow" -> slowMs = Math.max(0, Math.min(5000, Integer.parseInt(p[1])));
                case "stress" -> setStress(Math.max(0, Math.min(16, Integer.parseInt(p[1]))));
                case "errors" -> errorRatio = Math.max(0, Math.min(1, Double.parseDouble(p[1])));
                default -> { }
            }
        }
        System.out.printf("%s control: stress=%d errors=%.2f slow=%dms workers=%d down=%b%n",
                name, stressThreads.size(), errorRatio, slowMs, slots.size(), down);
        health(ex);
    }

    /** Starts or stops threads that burn CPU inside this container (a real noisy neighbour). */
    static void setStress(int n) {
        while (stressThreads.size() > n) {
            stressThreads.removeLast().interrupt();
        }
        while (stressThreads.size() < n) {
            Thread t = Thread.ofPlatform().daemon().start(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    burn(20_000);
                }
            });
            stressThreads.add(t);
        }
    }

    static void reply(HttpExchange ex, int status, String json, long startNanos) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("X-Server", name);
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
        if (startNanos >= 0) {
            responses.computeIfAbsent(status, k -> new LongAdder()).increment();
            latencyMicros.add((System.nanoTime() - startNanos) / 1000);
            latencyCount.increment();
        }
    }

    // ------------------------------------------------------------------ CPU work

    static final ThreadLocal<MessageDigest> SHA = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    });

    /** Real CPU work: chained SHA-256 over a 1 KiB buffer. */
    static String burn(long rounds) {
        MessageDigest md = SHA.get();
        byte[] buf = new byte[1024];
        ThreadLocalRandom.current().nextBytes(buf);
        byte[] h = buf;
        for (long i = 0; i < rounds; i++) {
            md.update(buf);
            h = md.digest(h);
            buf[(int) (i & 1023)] ^= h[0];
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : h) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    /** Hash rounds per millisecond of CPU on this machine (after JIT warm-up). */
    static long calibrate() {
        for (int i = 0; i < 5; i++) {
            burn(100_000);   // let the JIT compile the hot loop fully first
        }
        var bean = ManagementFactory.getThreadMXBean();
        long rounds = 100_000;
        long cpuStart = bean.getCurrentThreadCpuTime();
        burn(rounds);
        double ms = Math.max(1, (bean.getCurrentThreadCpuTime() - cpuStart) / 1e6);
        return Math.max(1, (long) (rounds / ms));
    }

    // ------------------------------------------------------------------ resource measurement

    /** Memory in use as a fraction of the container limit (or of the JVM heap outside a container). */
    static double memory() {
        try {
            Path cur = Path.of("/sys/fs/cgroup/memory.current");
            Path max = Path.of("/sys/fs/cgroup/memory.max");
            if (Files.exists(cur) && Files.exists(max)) {
                String m = Files.readString(max).trim();
                if (!m.equals("max")) {
                    return Long.parseLong(Files.readString(cur).trim()) / (double) Long.parseLong(m);
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) / (double) rt.maxMemory();
    }

    /** Samples container CPU usage once per second. */
    static final class CpuMeter {
        private volatile double utilisation;
        private final double limit = readLimit();

        double utilisation() {
            return utilisation;
        }

        double limitCpus() {
            return limit;
        }

        void run() {
            long lastUsage = usageMicros();
            long lastWall = System.nanoTime();
            while (true) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
                long usage = usageMicros();
                long wall = System.nanoTime();
                double used = (usage - lastUsage) / ((wall - lastWall) / 1000.0);
                utilisation = Math.max(0, Math.min(1, used / limit));
                lastUsage = usage;
                lastWall = wall;
            }
        }

        /** CPU time used by the container (cgroup v2) or this process, in microseconds. */
        private static long usageMicros() {
            try {
                Path stat = Path.of("/sys/fs/cgroup/cpu.stat");
                if (Files.exists(stat)) {
                    for (String line : Files.readAllLines(stat)) {
                        if (line.startsWith("usage_usec ")) {
                            return Long.parseLong(line.substring(11).trim());
                        }
                    }
                }
            } catch (Exception ignored) {
                // fall through
            }
            var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            return os.getProcessCpuTime() / 1000;
        }

        /** CPUs this container may use (CPU_LIMIT, else cgroup v2 cpu.max, else the processor count). */
        private static double readLimit() {
            try {
                String env = System.getenv("CPU_LIMIT");   // for hosts that do not show the limit in the cgroup
                if (env != null && !env.isBlank()) {
                    return Double.parseDouble(env.trim());
                }
                Path max = Path.of("/sys/fs/cgroup/cpu.max");
                if (Files.exists(max)) {
                    String[] p = Files.readString(max).trim().split("\\s+");
                    if (!p[0].equals("max")) {
                        return Double.parseDouble(p[0]) / Double.parseDouble(p[1]);
                    }
                }
            } catch (Exception ignored) {
                // fall through
            }
            return Runtime.getRuntime().availableProcessors();
        }
    }
}
