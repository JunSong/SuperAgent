package com.superagent.requirement;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** An MCP server in this JVM: streamable HTTP on a free port, one JSON-RPC message per POST. */
final class FakeMcpServer implements AutoCloseable {

    private final HttpServer server;
    private final FakeJiraMcp fake;

    FakeMcpServer(FakeJiraMcp fake) throws IOException {
        this.fake = fake;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String answer = fake.handle(body, exchange.getRequestHeaders().getFirst("Authorization"));
                if (answer == null) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        });
        server.start();
    }

    FakeJiraMcp fake() {
        return fake;
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    String deadUrl() throws IOException {
        int port;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        return "http://127.0.0.1:" + port + "/mcp";
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
