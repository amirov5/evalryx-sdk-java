# Evalryx Java SDK

Record what every LLM call costs with [Evalryx](https://evalryx.com) Spend, per customer and feature,
and ask before a call whether a customer is within budget. Java 17+, no dependencies. Apache-2.0.

```xml
<dependency>
    <groupId>com.evalryx</groupId>
    <artifactId>evalryx-java</artifactId>
    <version>0.1.0</version>
</dependency>
```

Create an API key with **Record AI calls (Spend)** (`calls:write`) for one project. The key is the
only setting (`EVALRYX_API_KEY`, or `apiKey(...)`).

## Record calls

```java
Tracker spend = Tracker.builder().build(); // reads EVALRYX_API_KEY; EVALRYX_API_URL only when self-hosted

spend.track(Call.builder("claude-opus-5-5")
        .provider("anthropic")
        .inputTokens(usage.inputTokens())
        .outputTokens(usage.outputTokens())
        .cacheReadTokens(usage.cacheReadInputTokens())
        .customerId("acme")
        .feature("support-reply")
        .latencyMs(elapsedMillis));
```

`track` never throws and never waits for the network. Calls go into a bounded queue (10,000) and one
daemon thread sends them in batches of up to 500, retrying 429 and 5xx answers. Each call gets a
time-ordered `callId` (UUIDv7), so a retried batch is stored once. Never put prompt or completion
text in a call. `droppedCalls()` counts calls that were not recorded, and the `com.evalryx.sdk`
logger (or your `onWarning`) says why. Call `close()` on shutdown; in Spring, declare the tracker as
a `@Bean` and it is closed for you.

## Customer budgets

Set a budget on the customer's row in Spend → Customers, then ask before an expensive call:

```java
Admission admission = spend.admission("acme");
if (!admission.allowed()) {
    throw new IllegalStateException("This customer's AI budget is used up");
}
String model = admission.degraded() ? "claude-haiku-5-5" : "claude-opus-5-5";
```

`decision()` is `allow`, `degrade` or `deny`, with `budgetKey()`, `spent()`, `limit()` and
`reasons()`. A customer without a budget gets `allow`. `admission` throws `EvalryxException` when the
API refuses or can't be reached; decide whether your app then allows or denies.

## Develop

```bash
mvn verify
```
