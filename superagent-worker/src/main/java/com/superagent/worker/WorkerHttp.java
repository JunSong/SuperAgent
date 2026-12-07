package com.superagent.worker;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * A large file to or from the control plane over HTTP: on the one-time path it gave, with the Worker's credential; or
 * a run's file for the Worker's file MCP, with that run's own token ({@link #runGet}, {@link #runPost}).
 */
public final class WorkerHttp {

    private final URI base;
    private final WorkerCredential credential;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** {@code server}: the control plane's connect address (ws/wss); paths are taken from its root over http(s). */
    public WorkerHttp(URI server, WorkerCredential credential) {
        String scheme = "wss".equals(server.getScheme()) ? "https" : "http";
        this.base = URI.create(scheme + "://" + server.getRawAuthority());
        this.credential = credential;
    }

    public InputStream get(String path) throws IOException {
        HttpResponse<InputStream> r = send(HttpRequest.newBuilder(uri(path)).GET(), HttpResponse.BodyHandlers.ofInputStream());
        if (r.statusCode() != 200) {
            r.body().close();
            throw new IOException("the control plane answered " + r.statusCode() + " for " + path);
        }
        return r.body();
    }

    public void put(String path, InputStream body) throws IOException {
        HttpResponse<Void> r = send(HttpRequest.newBuilder(uri(path)).PUT(HttpRequest.BodyPublishers.ofInputStream(() -> body)),
                HttpResponse.BodyHandlers.discarding());
        if (r.statusCode() / 100 != 2) {
            throw new IOException("the control plane answered " + r.statusCode() + " for " + path);
        }
    }

    /** A run's download, with its token: the answer as it came (the caller reads its status and headers). */
    public HttpResponse<InputStream> runGet(String path, String runToken) throws IOException {
        return send(HttpRequest.newBuilder(uri(path)).GET(), HttpResponse.BodyHandlers.ofInputStream(), runToken);
    }

    /** A run's upload, with its token; the answer's status and text. */
    public HttpResponse<String> runPost(String path, String runToken, InputStream body) throws IOException {
        return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> body)), HttpResponse.BodyHandlers.ofString(), runToken);
    }

    /** A part of a run's upload, with its token: the answer's status and text. */
    public HttpResponse<String> runPut(String path, String runToken, byte[] body, int length) throws IOException {
        return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body, 0, length)), HttpResponse.BodyHandlers.ofString(), runToken);
    }

    /** A run's request that carries nothing (starting or finishing an upload, asking where one is). */
    public HttpResponse<String> runCall(String method, String path, String runToken) throws IOException {
        return send(HttpRequest.newBuilder(uri(path)).method(method, HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.ofString(), runToken);
    }

    private URI uri(String path) {
        if (!path.startsWith("/") || path.startsWith("//")) {
            throw new IllegalArgumentException("not a path on the control plane: " + path); // never another host
        }
        return base.resolve(path);
    }

    private <T> HttpResponse<T> send(HttpRequest.Builder b, HttpResponse.BodyHandler<T> h) throws IOException {
        return send(b, h, credential.current());
    }

    private <T> HttpResponse<T> send(HttpRequest.Builder b, HttpResponse.BodyHandler<T> h, String bearer) throws IOException {
        try {
            return http.send(b.header("Authorization", "Bearer " + bearer).timeout(Duration.ofMinutes(30)).build(), h);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("interrupted transferring " + e.getMessage());
        }
    }
}
