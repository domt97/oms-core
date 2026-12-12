package com.dotran.oms.core.security;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Downloads the key set with a limit on the <em>whole</em> request, which Nimbus's {@code DefaultResourceRetriever}
 * does not have (its read timeout is per socket read, so a server sending one byte at a time never times out).
 * At {@code deadline} the connection is closed from a timer thread, which ends a read blocked on the status line, the
 * headers or the body; reads also stop at {@code maxBytes}. DNS lookup is not covered (OS resolver); {@link OmsTokenKeys}
 * never lets a request wait on this, so it bounds only the fetch thread.
 */
final class DeadlineResourceRetriever {

    /** One daemon thread for all instances: it only closes connections that passed their deadline. */
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "oms-jwks-deadline");
        thread.setDaemon(true);
        return thread;
    });

    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final long deadlineNanos;
    private final int maxBytes;

    DeadlineResourceRetriever(Duration connectTimeout, Duration readTimeout, Duration deadline, int maxBytes) {
        this.connectTimeoutMs = (int) connectTimeout.toMillis();
        this.readTimeoutMs = (int) readTimeout.toMillis();
        this.deadlineNanos = deadline.toNanos();
        this.maxBytes = maxBytes;
    }

    String fetch(URL url) throws IOException {
        long start = System.nanoTime();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        ScheduledFuture<?> watchdog = WATCHDOG.schedule(connection::disconnect, deadlineNanos, TimeUnit.NANOSECONDS);
        try {
            connection.setConnectTimeout(connectTimeoutMs);
            connection.setReadTimeout(readTimeoutMs);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            int status;
            try {
                status = connection.getResponseCode();
            } catch (IOException e) {
                throw System.nanoTime() - start > deadlineNanos
                        ? new IOException("Key set download passed its deadline", e) : e;
            }
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Key set request answered HTTP " + status);
            }
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = readBeforeDeadline(in, buffer, start)) != -1) {
                    if (body.size() + read > maxBytes) {
                        throw new IOException("Key set larger than " + maxBytes + " bytes");
                    }
                    body.write(buffer, 0, read);
                    if (System.nanoTime() - start > deadlineNanos) {
                        throw new IOException("Key set download passed its deadline");
                    }
                }
                return body.toString(StandardCharsets.UTF_8);
            }
        } finally {
            watchdog.cancel(false);
            connection.disconnect();
        }
    }

    private int readBeforeDeadline(InputStream in, byte[] buffer, long start) throws IOException {
        try {
            return in.read(buffer);
        } catch (IOException e) {
            throw System.nanoTime() - start > deadlineNanos
                    ? new IOException("Key set download passed its deadline", e) : e;
        }
    }
}
