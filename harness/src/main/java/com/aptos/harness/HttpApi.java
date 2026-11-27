package com.aptos.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

/** Thin black-box HTTP client over the Nginx entry point (Java 21 built-in HttpClient). */
final class HttpApi {

    record Resp(int status, JsonNode body, String servedBy, String raw) {
        boolean ok() { return status >= 200 && status < 300; }
    }

    final ObjectMapper mapper = new ObjectMapper();
    final ConcurrentHashMap<String, LongAdder> statusCounts = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, LongAdder> servedBy = new ConcurrentHashMap<>();
    final LongAdder retries = new LongAdder();

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String base;

    HttpApi(String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    Resp get(String path, Duration timeout) {
        return send(HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout).GET().build());
    }

    Resp post(String path, String json, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout);
        b.header("Content-Type", "application/json");
        return send((json == null ? b.POST(HttpRequest.BodyPublishers.noBody())
                : b.POST(HttpRequest.BodyPublishers.ofString(json))).build());
    }

    /** POST that retries on I/O errors, 5xx and 429 (safe: every endpoint used this way is idempotent). */
    Resp postWithRetry(String path, String json, Duration timeout, int maxAttempts) {
        Resp last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            last = post(path, json, timeout);
            if (last.status() >= 200 && last.status() < 300) {
                return last;
            }
            if (last.status() >= 400 && last.status() < 500 && last.status() != 429) {
                return last;               // permanent: a bug in the request, retrying cannot help
            }
            retries.increment();
            try {
                Thread.sleep(Math.min(2000, 25L << Math.min(attempt, 7)) + ThreadLocalRandom.current().nextInt(50));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return last;
            }
        }
        return last;
    }

    private Resp send(HttpRequest request) {
        try {
            HttpResponse<String> r = client.send(request, HttpResponse.BodyHandlers.ofString());
            String served = r.headers().firstValue("X-Served-By").orElse(null);
            statusCounts.computeIfAbsent(String.valueOf(r.statusCode()), k -> new LongAdder()).increment();
            if (served != null) {
                servedBy.computeIfAbsent(served, k -> new LongAdder()).increment();
            }
            JsonNode body = null;
            try {
                if (!r.body().isBlank()) {
                    body = mapper.readTree(r.body());
                }
            } catch (IOException ignored) {
                // non-JSON body (e.g. an Nginx HTML error page): body stays null
            }
            return new Resp(r.statusCode(), body, served, r.body());
        } catch (IOException e) {
            statusCounts.computeIfAbsent("IO_ERROR", k -> new LongAdder()).increment();
            return new Resp(-1, null, null, String.valueOf(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Resp(-1, null, null, "interrupted");
        }
    }
}
