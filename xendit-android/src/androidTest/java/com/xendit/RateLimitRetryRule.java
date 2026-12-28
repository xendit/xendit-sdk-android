package com.xendit;

import com.android.volley.VolleyError;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.Assert;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

/**
 * JUnit rule that:
 * 1. Captures assertions/errors raised on Volley's main-thread callbacks and rethrows them on the
 *    JUnit test thread so a failure cannot crash the instrumentation process and hang the suite.
 * 2. Paces outgoing requests and retries tests with backoff on HTTP 429 rate-limit responses.
 */
public class RateLimitRetryRule implements TestRule {

    private static final int MAX_RETRIES = 4;
    private static final long MIN_REQUEST_INTERVAL_MS = 1500L;
    private static final long[] BACKOFF_MS = { 5000L, 10000L, 20000L, 30000L };
    private static final long MAX_RETRY_AFTER_MS = 60000L;

    private static long lastRequestTimeMs = 0L;

    private final AtomicBoolean requestSent = new AtomicBoolean(false);
    private final AtomicBoolean callbackFinished = new AtomicBoolean(false);
    private final AtomicReference<Throwable> callbackFailure = new AtomicReference<>(null);

    static class RateLimitException extends RuntimeException {
        private final long retryAfterMs;

        RateLimitException(VolleyError error) {
            super("HTTP 429 rate limit response from API", error);
            this.retryAfterMs = parseRetryAfterMs(error);
        }

        long getRetryAfterMs() {
            return retryAfterMs;
        }

        private static long parseRetryAfterMs(VolleyError error) {
            if (error == null || error.networkResponse == null || error.networkResponse.headers == null) {
                return -1L;
            }
            for (Map.Entry<String, String> entry : error.networkResponse.headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase("Retry-After")) {
                    String value = entry.getValue();
                    if (value != null) {
                        try {
                            long seconds = Long.parseLong(value.trim());
                            if (seconds > 0) {
                                return seconds * 1000L;
                            }
                        } catch (NumberFormatException ignored) {
                            return -1L;
                        }
                    }
                }
            }
            return -1L;
        }
    }

    public void reset() {
        requestSent.set(false);
        callbackFinished.set(false);
        callbackFailure.set(null);
    }

    public void beforeRequest() {
        synchronized (RateLimitRetryRule.class) {
            long now = System.currentTimeMillis();
            long elapsed = now - lastRequestTimeMs;
            if (lastRequestTimeMs > 0L && elapsed < MIN_REQUEST_INTERVAL_MS) {
                long sleepMs = MIN_REQUEST_INTERVAL_MS - elapsed;
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            lastRequestTimeMs = System.currentTimeMillis();
        }
        requestSent.set(true);
    }

    public void runInCallback(Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            callbackFailure.compareAndSet(null, t);
        } finally {
            callbackFinished.set(true);
        }
    }

    public void handleError(VolleyError error, Runnable onNonRateLimitError) {
        if (error != null && error.networkResponse != null && error.networkResponse.statusCode == 429) {
            System.out.println("Rate limited (HTTP 429) for request; scheduling retry.");
            callbackFailure.compareAndSet(null, new RateLimitException(error));
            callbackFinished.set(true);
            return;
        }
        runInCallback(onNonRateLimitError);
    }

    public void awaitDone(final boolean[] done) {
        Awaitility.await().atMost(15, TimeUnit.SECONDS).until(() ->
            callbackFinished.get() || (!requestSent.get() && done[0]) || callbackFailure.get() != null
        );
        Throwable failure = callbackFailure.getAndSet(null);
        if (failure != null) {
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            throw new AssertionError(failure);
        }
        Assert.assertTrue("Callback finished without completing test", done[0]);
    }

    @Override
    public Statement apply(final Statement base, final Description description) {
        return new Statement() {
            @Override
            public void evaluate() throws Throwable {
                for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
                    reset();
                    try {
                        base.evaluate();
                        return;
                    } catch (RateLimitException e) {
                        if (attempt >= MAX_RETRIES) {
                            throw e;
                        }
                        long delayMs = e.getRetryAfterMs() > 0L
                            ? Math.min(e.getRetryAfterMs(), MAX_RETRY_AFTER_MS)
                            : BACKOFF_MS[attempt];
                        System.out.println(
                            "HTTP 429 in " + description.getDisplayName()
                                + " (attempt " + (attempt + 1) + "/" + (MAX_RETRIES + 1)
                                + "); retrying in " + delayMs + "ms"
                        );
                        Thread.sleep(delayMs);
                        synchronized (RateLimitRetryRule.class) {
                            lastRequestTimeMs = System.currentTimeMillis();
                        }
                    }
                }
            }
        };
    }
}
