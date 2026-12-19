package com.evalryx.sdk;

import java.security.SecureRandom;
import java.util.UUID;

/** UUIDv7 call IDs: time-ordered and unique, so calls sort by when they happened. */
public final class CallIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private CallIds() {
    }

    public static String next() {
        long millis = System.currentTimeMillis();
        long high = (millis << 16) | 0x7000L | (RANDOM.nextInt() & 0x0FFFL);
        long low = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(high, low).toString();
    }
}
