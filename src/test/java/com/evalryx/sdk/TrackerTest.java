package com.evalryx.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TrackerTest {

    record Received(String path, String authorization, Map<?, ?> body) {
    }

    record Answer(int status, String body, Map<String, String> headers) {
        static Answer json(int status, String body) {
            return new Answer(status, body, Map.of());
        }
    }

    private HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());

    private String serve(Function<Received, Answer> answer) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Received request = new Received(exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    (Map<?, ?>) Json.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            received.add(request);
            reply(exchange, answer.apply(request));
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static void reply(HttpExchange exchange, Answer answer) throws IOException {
        byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
        answer.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(answer.status(), bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private static Answer accepted(Received request) {
        List<?> calls = (List<?>) request.body().get("calls");
        List<Map<String, Object>> results = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            results.add(Map.of("index", i, "call_id", ((Map<?, ?>) calls.get(i)).get("call_id"), "status", "accepted"));
        }
        return Answer.json(200, Json.write(Map.of("accepted", calls.size(), "replayed", 0, "rejected", 0, "results", results)));
    }

    private Tracker tracker(String url, Tracker.Builder extra) {
        return extra.apiKey("evr_ak_test").baseUrl(url).flushInterval(Duration.ofMinutes(1))
                .retryDelay(Duration.ZERO).onWarning(warnings::add).build();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sendsCallsWithTheKeyOnlyAndNoContent() throws IOException {
        String url = serve(TrackerTest::accepted);
        try (Tracker spend = tracker(url, Tracker.builder())) {
            Call call = Call.builder("claude-opus-5-5").provider("anthropic").inputTokens(1200).outputTokens(300)
                    .customerId("acme").feature("support-reply").latencyMs(850).cacheReadTokens(100)
                    .reportedCost(new BigDecimal("0.012345"), "USD")
                    .occurredAt(Instant.parse("2026-12-19T10:00:00Z")).build();
            assertTrue(spend.track(call));
            assertTrue(spend.flush(Duration.ofSeconds(5)));
            assertEquals(1, spend.sentCalls());

            Received request = received.get(0);
            assertEquals("/api/v1/calls", request.path());
            assertEquals("Bearer evr_ak_test", request.authorization());
            Map<?, ?> body = (Map<?, ?>) ((List<?>) request.body().get("calls")).get(0);
            assertEquals(call.callId(), body.get("call_id"));
            assertEquals("2026-12-19T10:00:00Z", body.get("occurred_at"));
            assertEquals(new BigDecimal("1200"), body.get("input_tokens"));
            assertEquals("acme", body.get("customer_id"));
            assertEquals(new BigDecimal("0.012345"), body.get("reported_cost"));
            assertEquals("ok", body.get("status"));
            assertFalse(body.containsKey("prompt"));
        }
    }

    @Test
    void batchesAtMost500AndEachCallOnce() throws IOException {
        String url = serve(TrackerTest::accepted);
        try (Tracker spend = tracker(url, Tracker.builder())) {
            for (int i = 0; i < 1201; i++) {
                spend.track(Call.builder("m").inputTokens(i));
            }
            assertTrue(spend.flush(Duration.ofSeconds(10)));
        }
        Set<Object> ids = new HashSet<>();
        int largest = 0;
        for (Received request : received) {
            List<?> calls = (List<?>) request.body().get("calls");
            largest = Math.max(largest, calls.size());
            calls.forEach(call -> ids.add(((Map<?, ?>) call).get("call_id")));
        }
        assertEquals(500, largest);
        assertEquals(1201, ids.size());
    }

    @Test
    void retriesServerErrorsWithTheSameCallIds() throws IOException {
        AtomicInteger count = new AtomicInteger();
        String url = serve(request -> switch (count.getAndIncrement()) {
            case 0 -> Answer.json(503, "");
            case 1 -> new Answer(429, "", Map.of("Retry-After", "0"));
            default -> accepted(request);
        });
        try (Tracker spend = tracker(url, Tracker.builder())) {
            spend.track(Call.builder("m"));
            assertTrue(spend.flush(Duration.ofSeconds(5)));
            assertEquals(0, spend.droppedCalls());
        }
        assertEquals(3, received.size());
        Set<Object> ids = new HashSet<>();
        received.forEach(r -> ids.add(((Map<?, ?>) ((List<?>) r.body().get("calls")).get(0)).get("call_id")));
        assertEquals(1, ids.size());
    }

    @Test
    void neverThrowsAndCountsWhatItCouldNotRecord() throws IOException {
        String url = serve(request -> Answer.json(403, "{\"error\":{\"code\":\"forbidden\",\"message\":\"no\"}}"));
        try (Tracker spend = tracker(url, Tracker.builder())) {
            spend.track(Call.builder("m"));
            assertTrue(spend.flush(Duration.ofSeconds(5)));
            assertEquals(1, spend.droppedCalls());
            assertTrue(warnings.stream().anyMatch(w -> w.contains("did not record 1 calls") && w.contains("forbidden")));
        }
        try (Tracker full = tracker(url, Tracker.builder().queueCapacity(1).flushInterval(Duration.ofHours(1)))) {
            full.track(Call.builder("m"));
            assertFalse(full.track(Call.builder("m")));
            assertEquals(1, full.droppedCalls());
        }
    }

    @Test
    void addsTheTrackerEnvironmentUnlessTheCallNamesOne() throws IOException {
        String url = serve(TrackerTest::accepted);
        try (Tracker spend = tracker(url, Tracker.builder().environment("staging"))) {
            spend.track(Call.builder("a"));
            spend.track(Call.builder("b").environment("development"));
            assertTrue(spend.flush(Duration.ofSeconds(5)));
        }
        List<String> environments = new ArrayList<>();
        received.forEach(r -> ((List<?>) r.body().get("calls")).forEach(c -> environments.add((String) ((Map<?, ?>) c).get("environment"))));
        assertEquals(List.of("staging", "development"), environments);
    }

    @Test
    void admissionAnswersWithTheDecidingBudgetAndThrowsWhenRefused() throws IOException {
        String url = serve(request -> request.body().get("customer_id").equals("acme")
                ? Answer.json(200, "{\"decision\":\"degrade\",\"budget_key\":\"acme-monthly\",\"spent\":4.5,\"limit\":5,"
                        + "\"reasons\":[\"warning_reached\"],\"coverage_complete\":true}")
                : Answer.json(400, "{\"error\":{\"code\":\"validation_failed\",\"message\":\"x\"}}"));
        try (Tracker spend = tracker(url, Tracker.builder())) {
            Admission admission = spend.admission("acme");
            assertEquals("degrade", admission.decision());
            assertTrue(admission.allowed());
            assertTrue(admission.degraded());
            assertEquals(new BigDecimal("4.5"), admission.spent());
            assertEquals(List.of("warning_reached"), admission.reasons());
            assertEquals("/api/v1/calls/admission", received.get(0).path());
            EvalryxException refused = assertThrows(EvalryxException.class, () -> spend.admission(""));
            assertEquals(400, refused.status());
            assertEquals("validation_failed", refused.code());
        }
    }

    @Test
    void callIdsAreUuidV7() {
        String id = CallIds.next();
        assertTrue(id.matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"), id);
    }

    @Test
    void jsonRoundTripsWhatTheSdkSends() {
        Object read = Json.read(Json.write(Map.of("text", "a \"quote\"\n\u0001", "list", List.of(1, true))));
        assertEquals(Map.of("text", "a \"quote\"\n\u0001", "list", List.of(new BigDecimal("1"), true)), read);
    }
}
