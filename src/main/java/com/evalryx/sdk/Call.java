package com.evalryx.sdk;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One LLM call, as {@code POST /api/v1/calls} accepts it. Holds metadata only: never put prompt or
 * completion text in it. Build with {@link #builder(String)}.
 */
public final class Call {

    private final Map<String, Object> body;

    private Call(Map<String, Object> body) {
        this.body = body;
    }

    /** A call to {@code model}; the call ID, time and status default when {@link Builder#build()} runs. */
    public static Builder builder(String model) {
        return new Builder(model);
    }

    /** The ID this call is stored under; resending it records nothing new. */
    public String callId() {
        return (String) body.get("call_id");
    }

    Map<String, Object> body() {
        return body;
    }

    Call withDefault(String name, Object value) {
        if (value == null || body.containsKey(name)) {
            return this;
        }
        Map<String, Object> copy = new LinkedHashMap<>(body);
        copy.put(name, value);
        return new Call(Collections.unmodifiableMap(copy));
    }

    /** Fields of one call; every setter is optional except the model given to {@link Call#builder}. */
    public static final class Builder {
        private final Map<String, Object> fields = new LinkedHashMap<>();
        private String callId;
        private Instant occurredAt;
        private String status = "ok";

        private Builder(String model) {
            fields.put("model", Objects.requireNonNull(model, "model"));
        }

        public Builder callId(String value) {
            callId = value;
            return this;
        }

        public Builder occurredAt(Instant value) {
            occurredAt = value;
            return this;
        }

        public Builder inputTokens(long value) {
            return put("input_tokens", value);
        }

        public Builder outputTokens(long value) {
            return put("output_tokens", value);
        }

        public Builder provider(String value) {
            return put("provider", value);
        }

        public Builder customerId(String value) {
            return put("customer_id", value);
        }

        public Builder feature(String value) {
            return put("feature", value);
        }

        public Builder latencyMs(long value) {
            return put("latency_ms", value);
        }

        /** Marks the call failed, with the error's type, such as {@code RateLimitError}. */
        public Builder error(String errorType) {
            status = "error";
            return put("error_type", errorType);
        }

        public Builder cacheReadTokens(long value) {
            return put("cache_read_tokens", value);
        }

        public Builder cacheWrite5mTokens(long value) {
            return put("cache_write_5m_tokens", value);
        }

        public Builder cacheWrite1hTokens(long value) {
            return put("cache_write_1h_tokens", value);
        }

        /** A cost you computed yourself; Evalryx uses it instead of its price list. */
        public Builder reportedCost(BigDecimal cost, String currency) {
            put("reported_cost", cost);
            return put("reported_currency", currency);
        }

        public Builder signals(List<String> value) {
            return put("signals", value == null || value.isEmpty() ? null : List.copyOf(value));
        }

        public Builder metadata(Map<String, ?> value) {
            return put("metadata", value == null || value.isEmpty() ? null : Map.copyOf(value));
        }

        public Builder requestId(String value) {
            return put("request_id", value);
        }

        public Builder traceId(String value) {
            return put("trace_id", value);
        }

        public Builder userId(String value) {
            return put("user_id", value);
        }

        /** {@code development}, {@code staging} or {@code production}; defaults to the key's environment. */
        public Builder environment(String value) {
            return put("environment", value);
        }

        public Call build() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("call_id", callId != null ? callId : CallIds.next());
            body.put("occurred_at", (occurredAt != null ? occurredAt : Instant.now()).toString());
            body.put("model", fields.get("model"));
            body.put("input_tokens", fields.getOrDefault("input_tokens", 0L));
            body.put("output_tokens", fields.getOrDefault("output_tokens", 0L));
            body.put("status", status);
            fields.forEach((name, value) -> {
                if (!body.containsKey(name)) {
                    body.put(name, value);
                }
            });
            return new Call(Collections.unmodifiableMap(body));
        }

        private Builder put(String name, Object value) {
            if (value == null) {
                fields.remove(name);
            } else {
                fields.put(name, value);
            }
            return this;
        }
    }
}
