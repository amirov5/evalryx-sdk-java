package com.evalryx.sdk;

/** A request the Evalryx API refused, or that failed after the retries. */
public class EvalryxException extends RuntimeException {

    private final int status;
    private final String code;
    private final String requestId;

    public EvalryxException(int status, String code, String message, String requestId) {
        super(code + ": " + message + (requestId != null ? " (request " + requestId + ")" : ""));
        this.status = status;
        this.code = code;
        this.requestId = requestId;
    }

    /** The HTTP status, or 0 when no answer came. */
    public int status() {
        return status;
    }

    /** The API's error code, such as {@code validation_failed}, or {@code network_error}. */
    public String code() {
        return code;
    }

    public String requestId() {
        return requestId;
    }
}
