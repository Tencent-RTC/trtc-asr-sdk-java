package com.tencent.trtcasr.common;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Shared OkHttp-backed HTTP and WebSocket transport for Java 8+ compatibility.
 *
 * <p>All recognizers derive per-call/per-session clients via
 * {@link OkHttpClient#newBuilder()} from a single shared base client so the
 * connection pool and daemon dispatcher thread pool are reused without thread
 * leaks or JVM shutdown delays in short-lived CLI processes.
 */
public final class HttpTransport {
    private static final Pattern SENSITIVE_QUERY_PARAM =
            Pattern.compile("(?i)(usersig|signature)=[^&\\s,;\"']+");

    private static final OkHttpClient BASE_CLIENT = buildBaseClient();

    private HttpTransport() {
    }

    private static OkHttpClient buildBaseClient() {
        final AtomicInteger threadSeq = new AtomicInteger(1);
        ExecutorService executor = new ThreadPoolExecutor(
                0,
                Integer.MAX_VALUE,
                60L,
                TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "trtc-asr-http-" + threadSeq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
        Dispatcher dispatcher = new Dispatcher(executor);
        // Each live OkHttp WebSocket occupies a Dispatcher async slot for the
        // lifetime of its reader loop. Remove OkHttp's small defaults (64 / 5)
        // so high-concurrency servers can run thousands of concurrent streams
        // against the same ASR host without SDK-side throttling.
        dispatcher.setMaxRequests(Integer.MAX_VALUE);
        dispatcher.setMaxRequestsPerHost(Integer.MAX_VALUE);

        return new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(new ConnectionPool(128, 5, TimeUnit.MINUTES))
                // Do not silently retry non-idempotent POST requests (e.g. task creation).
                .retryOnConnectionFailure(false)
                .build();
    }

    /** Result of a synchronous HTTP request. */
    public static final class HttpResult {
        public final int statusCode;
        public final String body;

        HttpResult(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }

    /**
     * Derives a lightweight OkHttpClient sharing the global pool and dispatcher,
     * configured for a synchronous HTTP request.
     */
    public static OkHttpClient clientForHttp(Duration connectTimeout, Duration callTimeout) {
        long connectMs = toPositiveMillis(connectTimeout, 10_000L);
        long callMs = toPositiveMillis(callTimeout, 60_000L);
        return BASE_CLIENT.newBuilder()
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                .callTimeout(callMs, TimeUnit.MILLISECONDS)
                .readTimeout(callMs, TimeUnit.MILLISECONDS)
                .writeTimeout(callMs, TimeUnit.MILLISECONDS)
                .build();
    }

    /**
     * Derives a lightweight OkHttpClient sharing the global pool and dispatcher,
     * configured for a long-lived WebSocket connection.
     */
    public static OkHttpClient clientForWebSocket(Duration connectTimeout, Duration writeTimeout) {
        long connectMs = toPositiveMillis(connectTimeout, 10_000L);
        long writeMs = toPositiveMillis(writeTimeout, 5_000L);
        return BASE_CLIENT.newBuilder()
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                .writeTimeout(writeMs, TimeUnit.MILLISECONDS)
                // WebSocket streams are long-lived; idle/stop timeouts are enforced
                // by the ASR server (4008) and the recognizer lifecycle.
                .readTimeout(0L, TimeUnit.MILLISECONDS)
                .callTimeout(0L, TimeUnit.MILLISECONDS)
                .build();
    }

    /** Executes an HTTP POST and returns both the status code and UTF-8 body. */
    public static HttpResult post(String url, String contentType, byte[] body,
            Map<String, String> headers, Duration connectTimeout, Duration callTimeout)
            throws IOException {
        OkHttpClient client = clientForHttp(connectTimeout, callTimeout);
        byte[] payload = body == null ? new byte[0] : body;
        MediaType mediaType = MediaType.parse(contentType);
        RequestBody requestBody = RequestBody.create(payload, mediaType);

        Request.Builder builder = new Request.Builder()
                .url(url)
                .post(requestBody);
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                builder.header(entry.getKey(), entry.getValue());
            }
        }

        try (Response response = client.newCall(builder.build()).execute()) {
            ResponseBody responseBody = response.body();
            String text = responseBody == null
                    ? ""
                    : new String(responseBody.bytes(), StandardCharsets.UTF_8);
            return new HttpResult(response.code(), text);
        }
    }

    /** Java 8-compatible UTF-8 URL encoding (replaces JDK 10 URLEncoder.encode(String, Charset)). */
    public static String urlEncodeUtf8(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError("UTF-8 charset unavailable", e);
        }
    }

    /** Redacts usersig/signature query parameters so transport errors never leak credentials. */
    public static String sanitizeErrorMessage(String message) {
        if (message == null || message.isEmpty()) {
            return "";
        }
        return SENSITIVE_QUERY_PARAM.matcher(message).replaceAll("$1=***");
    }

    private static long toPositiveMillis(Duration duration, long defaultMs) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            return defaultMs;
        }
        return duration.toMillis();
    }
}
