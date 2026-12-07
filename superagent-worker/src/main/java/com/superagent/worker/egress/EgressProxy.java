package com.superagent.worker.egress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The way out of a run (12-06 §6.3): an HTTP proxy on this Worker's loopback that lets a run reach only the hosts its
 * {@link EgressPolicy} allows. HTTPS goes through as a tunnel ({@code CONNECT}); plain HTTP is forwarded one request
 * per connection. Under Docker it is a run's only way out (its container has no network); under bubblewrap the run is
 * pointed at it but could go around it.
 */
public final class EgressProxy implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(EgressProxy.class);
    private static final int MAX_HEAD = 64 * 1024;
    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;

    private final ServerSocket server;
    private final EgressPolicy policy;

    private EgressProxy(ServerSocket server, EgressPolicy policy) {
        this.server = server;
        this.policy = policy;
    }

    public static EgressProxy start(EgressPolicy policy) throws IOException {
        ServerSocket s = new ServerSocket(0, 128, InetAddress.getLoopbackAddress());
        EgressProxy proxy = new EgressProxy(s, policy);
        Thread.ofVirtual().name("egress-proxy").start(proxy::accept);
        log.info("egress proxy on {} ({})", proxy.address(), policy.open() ? "open: SUPERAGENT_EGRESS_ALLOW not set"
                : "only the hosts SUPERAGENT_EGRESS_ALLOW lists, and the vendors, registries, GitHub and the control plane");
        return proxy;
    }

    public int port() {
        return server.getLocalPort();
    }

    public String address() {
        return "http://127.0.0.1:" + port();
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                Thread.ofVirtual().name("egress").start(() -> serve(client));
            } catch (IOException e) {
                if (!server.isClosed()) {
                    log.warn("egress proxy: {}", e.toString());
                }
            }
        }
    }

    private void serve(Socket client) {
        try (client) {
            InputStream in = client.getInputStream();
            List<String> head = head(in);
            if (head.isEmpty()) {
                return;
            }
            String[] line = head.get(0).split(" ");
            if (line.length != 3) {
                refuse(client, 400, "not an HTTP proxy request");
                return;
            }
            if (line[0].equalsIgnoreCase("CONNECT")) {
                tunnel(client, in, line[1]);
            } else {
                forward(client, in, line, head.subList(1, head.size()));
            }
        } catch (IOException e) {
            log.debug("egress connection ended: {}", e.toString());
        }
    }

    private void tunnel(Socket client, InputStream in, String target) throws IOException {
        int colon = target.lastIndexOf(':');
        String host = colon < 0 ? target : target.substring(0, colon);
        int port = colon < 0 ? 443 : Integer.parseInt(target.substring(colon + 1));
        if (!allowed(client, host)) {
            return;
        }
        try (Socket upstream = connect(host, port)) {
            client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            client.getOutputStream().flush();
            pipe(client, in, upstream, false);
        } catch (IOException e) {
            refuse(client, 502, "can't reach " + host + ": " + e.getMessage());
        }
    }

    /** Plain HTTP: the request line made origin-form, the proxy's own headers dropped, one request per connection. */
    private void forward(Socket client, InputStream in, String[] line, List<String> headers) throws IOException {
        URI uri;
        try {
            uri = URI.create(line[1]);
        } catch (IllegalArgumentException e) {
            refuse(client, 400, "not a URL: " + line[1]);
            return;
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            refuse(client, 400, "only http:// URLs are forwarded; use CONNECT for https");
            return;
        }
        if (!allowed(client, uri.getHost())) {
            return;
        }
        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        StringBuilder out = new StringBuilder(line[0]).append(' ').append(path).append(' ').append(line[2]).append("\r\n");
        for (String h : headers) {
            String name = h.substring(0, Math.max(0, h.indexOf(':'))).strip().toLowerCase(Locale.ROOT);
            if (!name.startsWith("proxy-") && !name.equals("connection") && !name.equals("keep-alive")) {
                out.append(h).append("\r\n");
            }
        }
        out.append("Connection: close\r\n\r\n");
        try (Socket upstream = connect(uri.getHost(), uri.getPort() < 0 ? 80 : uri.getPort())) {
            upstream.getOutputStream().write(out.toString().getBytes(StandardCharsets.ISO_8859_1));
            pipe(client, in, upstream, true);
        } catch (IOException e) {
            refuse(client, 502, "can't reach " + uri.getHost() + ": " + e.getMessage());
        }
    }

    private boolean allowed(Socket client, String host) throws IOException {
        if (policy.allows(host)) {
            log.debug("egress to {}", host);
            return true;
        }
        log.info("egress to {} refused: not on this Worker's list", host);
        refuse(client, 403, "SuperAgent: a run on this Worker may not reach " + host
                + " (add it to the Worker's SUPERAGENT_EGRESS_ALLOW)");
        return false;
    }

    private static Socket connect(String host, int port) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MILLIS);
        return s;
    }

    /**
     * Both ways until both ends are done; one side finishing half-closes the other. {@code oneRequest}: plain HTTP is
     * one request per connection, so once its answer is through the client's connection is closed outright. Left
     * half-open, a client that pools connections would send its next request into one nobody reads, and wait forever.
     */
    private static void pipe(Socket client, InputStream fromClient, Socket upstream, boolean oneRequest) throws IOException {
        Thread up = Thread.ofVirtual().start(() -> {
            try {
                fromClient.transferTo(upstream.getOutputStream());
                upstream.shutdownOutput();
            } catch (IOException e) {
                closeQuietly(upstream);
            }
        });
        try {
            upstream.getInputStream().transferTo(client.getOutputStream());
            if (oneRequest) {
                closeQuietly(client);
                closeQuietly(upstream);
            } else {
                client.shutdownOutput();
            }
        } catch (IOException e) {
            closeQuietly(upstream);
        }
        try {
            up.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The request head's lines, read up to the blank line (not past it: what follows is the body or the tunnel). */
    private static List<String> head(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b, size = 0;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (++size > MAX_HEAD) {
                throw new IOException("request head too large");
            }
            byte[] a = buf.toByteArray();
            int n = a.length;
            if (n >= 4 && a[n - 4] == '\r' && a[n - 3] == '\n' && a[n - 2] == '\r' && a[n - 1] == '\n') {
                break;
            }
        }
        List<String> lines = new ArrayList<>();
        for (String l : buf.toString(StandardCharsets.ISO_8859_1).split("\r\n")) {
            if (!l.isEmpty()) {
                lines.add(l);
            }
        }
        return lines;
    }

    private static void refuse(Socket client, int status, String message) throws IOException {
        byte[] body = (message + "\n").getBytes(StandardCharsets.UTF_8);
        String reason = switch (status) {
            case 400 -> "Bad Request";
            case 403 -> "Forbidden";
            default -> "Bad Gateway";
        };
        OutputStream out = client.getOutputStream();
        out.write(("HTTP/1.1 " + status + " " + reason + "\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // already gone
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
