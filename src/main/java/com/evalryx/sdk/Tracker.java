package com.evalryx.sdk;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Records LLM calls for Evalryx Spend without slowing down or breaking the application.
 *
 * <ul>
 *   <li>{@link #track(Call)} only puts the call in a bounded queue and returns at once; one daemon
 *       thread sends batches of up to 500 to {@code POST /api/v1/calls}.</li>
 *   <li>429 and 5xx answers are retried with the same call IDs, so a retried batch is stored once.</li>
 *   <li>Nothing is thrown into the caller: a full queue, a refusal or an unreachable API drops the
 *       calls and counts them ({@link #droppedCalls()}).</li>
 *   <li>{@link #close()} sends what is queued. Call it on shutdown (Spring calls it for a {@code @Bean}).</li>
 * </ul>
 *
 * <pre>{@code
 * Tracker spend = Tracker.builder().apiKey(System.getenv("EVALRYX_API_KEY")).build();
 * spend.track(Call.builder("claude-opus-5-5").provider("anthropic")
 *         .inputTokens(812).outputTokens(96).customerId("acme").feature("support-reply").latencyMs(1240)
 *         .build());
 * }</pre>
 */
public final class Tracker implements AutoCloseable {

    public static final String DEFAULT_API_URL = "https://api.evalryx.com";
    public static final int MAX_CALLS_PER_REQUEST = 500;
    private static final Logger log = Logger.getLogger("com.evalryx.sdk");
    private static final long MAX_RETRY_AFTER_MILLIS = 60_000;

    private final String base;
    private final String apiKey;
    private final String environment;
    private final Duration timeout;
    private final Duration shutdownTimeout;
    private final long flushIntervalMillis;
    private final int maxAttempts;
    private final long retryDelayMillis;
    private final HttpClient http;
    private final Consumer<String> warn;
    private final BlockingQueue<Call> queue;
    private final Thread sender;
    private final Object idle = new Object();
    private final Object wakeLock = new Object();
    private boolean wakeRequested;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private volatile boolean closed;

    private Tracker(Builder builder) {
        String url = (builder.baseUrl != null ? builder.baseUrl : env("EVALRYX_API_URL", DEFAULT_API_URL))
                .replaceAll("/+$", "");
        this.base = url.endsWith("/api/v1") ? url : url + "/api/v1";
        this.apiKey = builder.apiKey != null ? builder.apiKey : env("EVALRYX_API_KEY", null);
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Set apiKey or EVALRYX_API_KEY");
        }
        this.environment = builder.environment;
        this.timeout = builder.timeout;
        this.shutdownTimeout = builder.shutdownTimeout;
        this.flushIntervalMillis = builder.flushInterval.toMillis();
        this.maxAttempts = Math.max(1, builder.maxAttempts);
        this.retryDelayMillis = builder.retryDelay.toMillis();
        this.http = builder.httpClient != null ? builder.httpClient
                : HttpClient.newBuilder().connectTimeout(timeout).build();
        this.warn = builder.onWarning != null ? builder.onWarning : message -> log.warning("Evalryx: " + message);
        this.queue = new ArrayBlockingQueue<>(builder.queueCapacity);
        this.sender = new Thread(this::sendLoop, "evalryx-calls");
        this.sender.setDaemon(true);
        this.sender.start();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Queues the call; returns at once and never throws. False when it was dropped. */
    public boolean track(Call call) {
        if (call == null || closed) {
            dropped.incrementAndGet();
            return false;
        }
        if (!queue.offer(call.withDefault("environment", environment))) {
            dropped.incrementAndGet();
            warn.accept("call queue is full; dropped call " + call.callId());
            return false;
        }
        if (queue.size() >= MAX_CALLS_PER_REQUEST) {
            wake();
        }
        return true;
    }

    /** Builds and queues a call; an invalid builder drops it instead of throwing. */
    public boolean track(Call.Builder builder) {
        try {
            return track(builder.build());
        } catch (RuntimeException invalid) {
            dropped.incrementAndGet();
            warn.accept("invalid call: " + invalid.getMessage());
            return false;
        }
    }

    /** Waits until queued calls were sent or given up, up to {@code wait}. True when the queue emptied. */
    public boolean flush(Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        wake();
        synchronized (idle) {
            while (!queue.isEmpty() || inFlight.get() > 0) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0) {
                    return false;
                }
                try {
                    idle.wait(Math.min(left, 50));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }

    /** Calls the API accepted or recognised as already stored. */
    public long sentCalls() {
        return sent.get();
    }

    /** Calls not recorded: queue full, invalid, refused or unreachable API. */
    public long droppedCalls() {
        return dropped.get();
    }

    /**
     * Asks before a call whether {@code customerId} may make it. Throws {@link EvalryxException} when
     * the API refuses or can't be reached; decide whether your app then allows or denies.
     */
    public Admission admission(String customerId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("customer_id", customerId);
        if (environment != null) {
            body.put("environment", environment);
        }
        Map<?, ?> reply = (Map<?, ?>) post("/calls/admission", body);
        List<String> reasons = new ArrayList<>();
        if (reply.get("reasons") instanceof List<?> list) {
            list.forEach(item -> reasons.add(String.valueOf(item)));
        }
        return new Admission(
                reply.get("decision") instanceof String decision ? decision : "allow",
                (String) reply.get("budget_key"),
                (String) reply.get("currency"),
                (BigDecimal) reply.get("spent"),
                (BigDecimal) reply.get("limit"),
                (BigDecimal) reply.get("warning_amount"),
                (String) reply.get("period_end"),
                !Boolean.FALSE.equals(reply.get("coverage_complete")),
                List.copyOf(reasons));
    }

    /** Stops accepting calls and sends what is queued, up to the shutdown timeout. */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        flush(shutdownTimeout);
        closed = true;
        wake();
        try {
            sender.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int left = queue.size();
        if (left > 0) {
            dropped.addAndGet(left);
            queue.clear();
            warn.accept(left + " call(s) not sent before shutdown");
        }
    }

    private void wake() {
        synchronized (wakeLock) {
            wakeRequested = true;
            wakeLock.notifyAll();
        }
    }

    private void sendLoop() {
        while (true) {
            synchronized (wakeLock) {
                if (!wakeRequested && !closed && queue.size() < MAX_CALLS_PER_REQUEST) {
                    try {
                        wakeLock.wait(flushIntervalMillis);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                wakeRequested = false;
            }
            while (true) {
                List<Call> batch = new ArrayList<>(MAX_CALLS_PER_REQUEST);
                synchronized (idle) {
                    queue.drainTo(batch, MAX_CALLS_PER_REQUEST);
                    inFlight.addAndGet(batch.size());
                }
                if (batch.isEmpty()) {
                    break;
                }
                try {
                    send(batch);
                } finally {
                    synchronized (idle) {
                        inFlight.addAndGet(-batch.size());
                        idle.notifyAll();
                    }
                }
            }
            synchronized (idle) {
                idle.notifyAll();
            }
            if (closed && queue.isEmpty()) {
                return;
            }
        }
    }

    private void send(List<Call> batch) {
        List<Map<String, Object>> calls = new ArrayList<>(batch.size());
        batch.forEach(call -> calls.add(call.body()));
        try {
            Object reply = post("/calls", Map.of("calls", calls));
            int rejected = 0;
            if (reply instanceof Map<?, ?> map && map.get("results") instanceof List<?> results) {
                for (Object item : results) {
                    if (item instanceof Map<?, ?> result && "rejected".equals(result.get("status"))) {
                        rejected++;
                        warn.accept("rejected call " + result.get("call_id") + ": " + result.get("reason")
                                + (result.get("message") != null ? " " + result.get("message") : ""));
                    }
                }
            }
            sent.addAndGet(batch.size() - rejected);
            dropped.addAndGet(rejected);
        } catch (EvalryxException error) {
            dropped.addAndGet(batch.size());
            warn.accept("did not record " + batch.size() + " calls: " + error.getMessage());
        } catch (RuntimeException error) {
            dropped.addAndGet(batch.size());
            log.log(Level.WARNING, "Evalryx: did not record " + batch.size() + " calls", error);
        }
    }

    private Object post(String path, Object body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)))
                .build();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpResponse<String> response;
            try {
                response = http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                if (attempt == maxAttempts) {
                    throw new EvalryxException(0, "network_error", e.getClass().getSimpleName(), null);
                }
                pause(retryDelayMillis << (attempt - 1));
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EvalryxException(0, "network_error", "interrupted", null);
            }
            int status = response.statusCode();
            if (status < 400) {
                return response.body() == null || response.body().isBlank() ? Map.of() : Json.read(response.body());
            }
            if (attempt < maxAttempts && (status == 429 || status >= 500)) {
                pause(retryAfter(response).orElse(retryDelayMillis << (attempt - 1)));
                continue;
            }
            throw error(response);
        }
        throw new IllegalStateException("unreachable");
    }

    private static java.util.Optional<Long> retryAfter(HttpResponse<String> response) {
        return response.headers().firstValue("retry-after").flatMap(value -> {
            try {
                return java.util.Optional.of(Math.min(MAX_RETRY_AFTER_MILLIS, Math.max(0, (long) (Double.parseDouble(value) * 1000))));
            } catch (NumberFormatException e) {
                return java.util.Optional.empty();
            }
        });
    }

    private static EvalryxException error(HttpResponse<String> response) {
        String code = "http_" + response.statusCode();
        String message = "HTTP " + response.statusCode();
        String requestId = response.headers().firstValue("x-request-id").orElse(null);
        try {
            if (Json.read(response.body()) instanceof Map<?, ?> map && map.get("error") instanceof Map<?, ?> error) {
                code = error.get("code") instanceof String c ? c : code;
                message = error.get("message") instanceof String m ? m : message;
                requestId = error.get("request_id") instanceof String r ? r : requestId;
            }
        } catch (RuntimeException ignored) {
            return new EvalryxException(response.statusCode(), code, message, requestId);
        }
        return new EvalryxException(response.statusCode(), code, message, requestId);
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** Settings for a {@link Tracker}; only the API key is needed. */
    public static final class Builder {
        private String apiKey;
        private String baseUrl;
        private String environment;
        private Duration timeout = Duration.ofSeconds(10);
        private Duration shutdownTimeout = Duration.ofSeconds(5);
        private Duration flushInterval = Duration.ofSeconds(1);
        private Duration retryDelay = Duration.ofMillis(500);
        private int maxAttempts = 3;
        private int queueCapacity = 10_000;
        private HttpClient httpClient;
        private Consumer<String> onWarning;

        private Builder() {
        }

        /** Defaults to {@code EVALRYX_API_KEY}. Needs the {@code calls:write} scope. */
        public Builder apiKey(String value) {
            apiKey = value;
            return this;
        }

        /** Defaults to {@code EVALRYX_API_URL}, else the hosted Evalryx API. */
        public Builder baseUrl(String value) {
            baseUrl = value;
            return this;
        }

        public Builder environment(String value) {
            environment = value;
            return this;
        }

        public Builder timeout(Duration value) {
            timeout = value;
            return this;
        }

        public Builder shutdownTimeout(Duration value) {
            shutdownTimeout = value;
            return this;
        }

        public Builder flushInterval(Duration value) {
            flushInterval = value;
            return this;
        }

        public Builder retryDelay(Duration value) {
            retryDelay = value;
            return this;
        }

        public Builder maxAttempts(int value) {
            maxAttempts = value;
            return this;
        }

        public Builder queueCapacity(int value) {
            queueCapacity = value;
            return this;
        }

        public Builder httpClient(HttpClient value) {
            httpClient = value;
            return this;
        }

        /** Where warnings go; defaults to the {@code com.evalryx.sdk} java.util.logging logger. */
        public Builder onWarning(Consumer<String> value) {
            onWarning = value;
            return this;
        }

        public Tracker build() {
            return new Tracker(this);
        }
    }
}
