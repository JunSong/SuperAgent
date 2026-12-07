package com.superagent.worker.egress;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** A run's way out: only to the hosts on the Worker's list, HTTPS as a tunnel, plain HTTP forwarded. */
class EgressProxyTest {

    @Test
    void theListHasTheVendorsTheRegistriesTheControlPlaneAndWhatTheOperatorAdds() {
        EgressPolicy p = EgressPolicy.of("git.acme.internal, *.corp.example", "https://superagent.acme.com:8443");
        assertThat(List.of("api.anthropic.com", "api.deepseek.com", "dashscope.aliyuncs.com", "registry.npmjs.org",
                "github.com", "codeload.github.com", "superagent.acme.com", "git.acme.internal", "corp.example",
                "a.b.corp.example", "API.ANTHROPIC.COM.")).allMatch(p::allows);
        assertThat(List.of("evil.example", "evilgithub.com", "github.com.evil.example", "oss.aliyuncs.com", ""))
                .noneMatch(p::allows);
        assertThat(EgressPolicy.of("*", null).allows("anything.example")).isTrue();
        // Nothing listed: open (the run's own git server, intranet, connectors' APIs keep working).
        assertThat(EgressPolicy.of(null, "https://superagent.acme.com").allows("git.acme.internal")).isTrue();
        assertThat(EgressPolicy.of(" ", null).open()).isTrue();
        assertThat(p.open()).isFalse();
    }

    @Test
    void anAllowedHostIsReachedAndAnyOtherGetsWhyNot() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.createContext("/", x -> {
            seen.add(x.getRequestURI() + " proxy-auth=" + x.getRequestHeaders().getFirst("Proxy-Authorization"));
            byte[] b = "upstream".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        upstream.start();
        int port = upstream.getAddress().getPort();
        try (EgressProxy proxy = EgressProxy.start(EgressPolicy.of("127.0.0.1", null))) {
            // Plain HTTP: forwarded in origin form, the proxy's own headers left behind.
            HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", proxy.port())))
                    .build();
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/a?b=1"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("upstream");
            assertThat(seen).containsExactly("/a?b=1 proxy-auth=null");

            // CONNECT: a tunnel, whatever goes through it.
            assertThat(viaTunnel(proxy.port(), "127.0.0.1:" + port, "GET /t HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
                    .startsWith("HTTP/1.1 200 Connection Established").contains("upstream");

            // Not on the list: refused, saying how to allow it; nothing reached.
            assertThat(viaTunnel(proxy.port(), "exfil.example:443", ""))
                    .startsWith("HTTP/1.1 403").contains("exfil.example").contains("SUPERAGENT_EGRESS_ALLOW");
            HttpResponse<String> no = http.send(HttpRequest.newBuilder(URI.create("http://exfil.example/x")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(no.statusCode()).isEqualTo(403);
            assertThat(seen).hasSize(2);
        } finally {
            upstream.stop(0);
        }
    }

    private static String viaTunnel(int proxyPort, String target, String then) throws Exception {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), proxyPort)) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            out.write(("CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = s.getInputStream();
            StringBuilder got = new StringBuilder();
            // the proxy's answer first, then what goes through the tunnel
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            got.append(new String(buf, 0, Math.max(n, 0), StandardCharsets.ISO_8859_1));
            if (got.toString().startsWith("HTTP/1.1 200") && !then.isEmpty()) {
                out.write(then.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
            got.append(new String(in.readAllBytes(), StandardCharsets.ISO_8859_1));
            return got.toString();
        }
    }
}
