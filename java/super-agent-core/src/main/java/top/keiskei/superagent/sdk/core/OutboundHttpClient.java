package top.keiskei.superagent.sdk.core;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class OutboundHttpClient {
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

    private final OutboundNetworkPolicy policy;
    private final OkHttpClient client;

    public OutboundHttpClient(OutboundNetworkPolicy policy) {
        this(policy, 10_000);
    }

    public OutboundHttpClient(OutboundNetworkPolicy policy, long connectTimeoutMillis) {
        if (connectTimeoutMillis <= 0) throw new IllegalArgumentException("connectTimeoutMillis must be positive");
        this.policy = policy;
        this.client = new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
                .dns(policy::resolveAddresses)
                .build();
    }

    public OutboundResponse send(OutboundRequest input) throws IOException {
        return send(input, null);
    }

    public OutboundResponse send(OutboundRequest input, CancellationToken cancellation) throws IOException {
        if (cancellation != null) cancellation.throwIfCancelled();
        long deadline = System.nanoTime() + input.timeout().toNanos();
        URI source = input.uri();
        policy.authorize(source);
        Request request = okRequest(input);
        int redirects = 0;
        while (true) {
            if (cancellation != null) cancellation.throwIfCancelled();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("Outbound request timed out");
            Response response = execute(request, Duration.ofNanos(remaining), cancellation);
            if (!REDIRECTS.contains(response.code())) {
                long length = request.method().equals("HEAD") ? 0 : response.body() == null ? 0 : response.body().contentLength();
                if (length > OutboundNetworkPolicy.maxResponseBytes()) {
                    response.close();
                    throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Outbound response exceeds the size limit");
                }
                InputStream sourceStream = request.method().equals("HEAD") || response.body() == null
                        ? InputStream.nullInputStream() : response.body().source().inputStream();
                InputStream body = new BoundedInputStream(sourceStream, OutboundNetworkPolicy.maxResponseBytes());
                return new OutboundResponse(response.code(), response.headers().toMultimap(), body, request.url().uri());
            }
            try {
                URI target = redirectTarget(source, response);
                if (++redirects > OutboundNetworkPolicy.maxRedirects()) {
                    throw new SuperAgentException(ErrorCode.NETWORK_POLICY_DENIED, "Outbound redirect limit exceeded");
                }
                policy.authorizeRedirect(source, target);
                long redirectRemaining = (deadline - System.nanoTime()) / 1_000_000;
                if (redirectRemaining <= 0) throw new java.net.SocketTimeoutException("Outbound request timed out");
                OutboundRequest redirected = redirectedRequest(input, source, target, response.code(), Duration.ofMillis(redirectRemaining));
                request = okRequest(redirected);
                source = target;
                input = redirected;
            } finally {
                response.close();
            }
        }
    }

    private Response execute(Request request, Duration timeout, CancellationToken cancellation) throws IOException {
        okhttp3.Call call = client.newCall(request);
        call.timeout().timeout(timeout.toNanos(), TimeUnit.NANOSECONDS);
        if (cancellation == null) return call.execute();
        cancellation.throwIfCancelled();
        Runnable unregister = cancellation.onCancel(call::cancel);
        try {
            return call.execute();
        } finally {
            unregister.run();
        }
    }

    private static Request okRequest(OutboundRequest input) throws IOException {
        Request.Builder builder = new Request.Builder().url(input.uri().toURL());
        builder.method(input.method(), input.body().length == 0 && Set.of("GET", "HEAD").contains(input.method())
                ? null : RequestBody.create(input.body(), MediaType.get(input.contentType())));
        input.headers().forEach(builder::header);
        return builder.build();
    }

    private static URI redirectTarget(URI source, Response response) {
        String location = response.header("Location");
        if (location == null || location.isBlank()) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Outbound redirect is missing Location");
        }
        try { return source.resolve(location); }
        catch (IllegalArgumentException error) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Outbound redirect target is invalid");
        }
    }

    private static OutboundRequest redirectedRequest(OutboundRequest previous, URI source, URI target,
                                                      int status, Duration timeout) {
        boolean safeMethod = Set.of("GET", "HEAD", "OPTIONS", "TRACE").contains(previous.method());
        boolean preserveBody = safeMethod || ((status == 307 || status == 308) && previous.body().length > 0);
        String method = previous.method().equals("HEAD") ? "HEAD" : preserveBody ? previous.method() : "GET";
        Map<String, String> headers = new LinkedHashMap<>();
        previous.headers().forEach((name, value) -> {
            if (!OutboundNetworkPolicy.isSameOrigin(source, target)
                    && (name.equalsIgnoreCase("Authorization") || name.equalsIgnoreCase("Proxy-Authorization")
                    || name.equalsIgnoreCase("Cookie"))) return;
            if (!preserveBody && name.equalsIgnoreCase("Content-Length")) return;
            headers.put(name, value);
        });
        return new OutboundRequest(target, method, headers, preserveBody ? previous.body() : new byte[0], timeout);
    }

    public record OutboundRequest(URI uri, String method, Map<String, String> headers, byte[] body, Duration timeout,
                                  String contentType) {
        public OutboundRequest(URI uri, String method, Map<String, String> headers, byte[] body, Duration timeout) {
            this(uri, method, headers, body, timeout, "application/json; charset=utf-8");
        }

        public OutboundRequest {
            if (uri == null || method == null || !method.matches("[A-Za-z]+")) {
                throw new IllegalArgumentException("Outbound request is incomplete");
            }
            method = method.toUpperCase(Locale.ROOT);
            Map<String, String> validated = new LinkedHashMap<>();
            headers.forEach((name, value) -> {
                if (name == null || !name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
                        || value == null || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                    throw new IllegalArgumentException("Invalid outbound header");
                }
                validated.put(name, value);
            });
            headers = Map.copyOf(validated);
            body = body == null ? new byte[0] : body.clone();
            if (timeout == null || timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("timeout must be positive");
            if (contentType == null || contentType.isBlank()) throw new IllegalArgumentException("contentType is required");
            MediaType.get(contentType);
        }
    }

    public record OutboundResponse(int statusCode, Map<String, List<String>> headers, InputStream body, URI uri) {
        public OutboundResponse {
            headers = Map.copyOf(headers);
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private final int maximum;
        private int count;

        private BoundedInputStream(InputStream input, int maximum) {
            super(input);
            this.maximum = maximum;
        }

        @Override public int read() throws IOException {
            int value = in.read();
            if (value >= 0) increment(1);
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            int value = in.read(buffer, offset, length);
            if (value > 0) increment(value);
            return value;
        }

        @Override public long skip(long amount) throws IOException {
            long value = in.skip(amount);
            if (value > 0) increment((int) Math.min(value, Integer.MAX_VALUE));
            return value;
        }

        private void increment(int amount) {
            if (amount > maximum - count) {
                count = maximum + 1;
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Outbound response exceeds the size limit");
            }
            count += amount;
        }
    }
}
