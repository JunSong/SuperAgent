package com.superagent.runtime.sandbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Runs first inside a run's container (which has no network), with the Worker's own JVM: listens on the container's
 * 127.0.0.1 at the ports of the Worker's own services (model gateway, file MCP, egress proxy), carries each connection
 * over the Worker's socket ({@link PortBridge}) to the same port on the Worker, then starts the run and ends with it.
 * So the addresses a run was given work unchanged, and they are all it can reach.
 *
 * <p>Copied out as one class file and run on its own: JDK classes only, no nested classes, nothing printed to stdout
 * (the run's own output).
 *
 * <p>{@code RunRelay <socket> <port,port,...> -- <command...>}
 */
public final class RunRelay {

    private RunRelay() {
    }

    public static void main(String[] args) throws Exception {
        int dash = Arrays.asList(args).indexOf("--");
        if (dash != 2 || args.length < 4) {
            System.err.println("usage: RunRelay <socket> <port,...> -- <command...>");
            System.exit(2);
        }
        UnixDomainSocketAddress bridge = UnixDomainSocketAddress.of(args[0]);
        for (String p : args[1].split(",")) {
            if (!p.isBlank()) {
                ServerSocket listening = new ServerSocket(Integer.parseInt(p.strip()), 128, InetAddress.getLoopbackAddress());
                Thread.ofVirtual().start(() -> accept(listening, bridge));
            }
        }
        List<String> command = Arrays.asList(args).subList(3, args.length);
        Process run = new ProcessBuilder(command).inheritIO().start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            run.destroy();
            try {
                run.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            run.destroyForcibly();
        }));
        System.exit(run.waitFor());
    }

    private static void accept(ServerSocket listening, UnixDomainSocketAddress bridge) {
        while (true) {
            try {
                Socket client = listening.accept();
                Thread.ofVirtual().start(() -> carry(client, listening.getLocalPort(), bridge));
            } catch (IOException e) {
                return;
            }
        }
    }

    /** One connection both ways: the port first, then bytes. (The channel itself, not Channels' streams, which lock.) */
    private static void carry(Socket client, int port, UnixDomainSocketAddress bridge) {
        try (client; SocketChannel worker = SocketChannel.open(bridge)) {
            write(worker, (port + "\n").getBytes(StandardCharsets.US_ASCII), 0, (port + "\n").length());
            InputStream fromClient = client.getInputStream();
            Thread up = Thread.ofVirtual().start(() -> {
                byte[] buf = new byte[16384];
                try {
                    for (int n; (n = fromClient.read(buf)) >= 0; ) {
                        write(worker, buf, 0, n);
                    }
                    worker.shutdownOutput();
                } catch (IOException e) {
                    close(worker);
                }
            });
            OutputStream toClient = client.getOutputStream();
            ByteBuffer bb = ByteBuffer.allocate(16384);
            try {
                while (worker.read(bb.clear()) >= 0) {
                    toClient.write(bb.array(), 0, bb.position());
                    toClient.flush();
                }
                client.shutdownOutput();
            } catch (IOException e) {
                close(worker);
            }
            up.join();
        } catch (IOException e) {
            // the Worker's side is gone: this connection ends
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void write(SocketChannel ch, byte[] b, int off, int len) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(b, off, len);
        while (bb.hasRemaining()) {
            ch.write(bb);
        }
    }

    private static void close(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // already closed
        }
    }
}
