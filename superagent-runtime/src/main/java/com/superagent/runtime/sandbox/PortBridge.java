package com.superagent.runtime.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * The Worker's end of its runs' relays ({@link RunRelay}): a Unix socket, mounted into each container, that carries a
 * connection to one of the Worker's own loopback ports, and only those it was given (model gateway, file MCP, egress
 * proxy). A connection starts with the port, one line.
 */
final class PortBridge implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PortBridge.class);

    private final ServerSocketChannel server;
    private final Set<Integer> ports;

    private PortBridge(ServerSocketChannel server, Set<Integer> ports) {
        this.server = server;
        this.ports = Set.copyOf(ports);
    }

    static PortBridge start(Path socket, Set<Integer> ports) throws IOException {
        Files.createDirectories(socket.getParent());
        Files.deleteIfExists(socket); // the last start's
        ServerSocketChannel s = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        s.bind(UnixDomainSocketAddress.of(socket));
        PortBridge bridge = new PortBridge(s, ports);
        Thread.ofVirtual().name("port-bridge").start(bridge::accept);
        return bridge;
    }

    private void accept() {
        while (server.isOpen()) {
            try {
                SocketChannel run = server.accept();
                Thread.ofVirtual().name("port-bridge").start(() -> carry(run));
            } catch (IOException e) {
                if (server.isOpen()) {
                    log.warn("run bridge: {}", e.toString());
                }
            }
        }
    }

    private void carry(SocketChannel run) {
        try (run) {
            int port = port(run);
            if (!ports.contains(port)) {
                log.info("a run asked its bridge for port {}: not one of the Worker's own, refused", port);
                return;
            }
            try (SocketChannel worker = SocketChannel.open(new InetSocketAddress(InetAddress.getLoopbackAddress(), port))) {
                Thread up = Thread.ofVirtual().start(() -> pump(run, worker));
                pump(worker, run);
                up.join();
            }
        } catch (IOException e) {
            log.debug("run bridge connection ended: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The first line, a port number; read a byte at a time so nothing after it is taken. */
    private static int port(SocketChannel ch) throws IOException {
        ByteBuffer one = ByteBuffer.allocate(1);
        StringBuilder line = new StringBuilder();
        while (line.length() < 6) {
            one.clear();
            if (ch.read(one) < 0) {
                return -1;
            }
            char c = (char) one.get(0);
            if (c == '\n') {
                break;
            }
            line.append(c);
        }
        try {
            return Integer.parseInt(line.toString().strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** {@code from} into {@code to} until it ends; then {@code to} is half-closed. A failure closes both. */
    private static void pump(SocketChannel from, SocketChannel to) {
        ByteBuffer bb = ByteBuffer.allocate(16384);
        try {
            while (from.read(bb.clear()) >= 0) {
                bb.flip();
                while (bb.hasRemaining()) {
                    to.write(bb);
                }
            }
            to.shutdownOutput();
        } catch (IOException e) {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private static void closeQuietly(SocketChannel c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
