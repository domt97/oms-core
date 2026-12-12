package com.dotran.oms.core.security;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("DeadlineResourceRetriever")
class DeadlineResourceRetrieverTest {

    private HttpServer server;
    private final DeadlineResourceRetriever retriever = new DeadlineResourceRetriever(
            Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(1), 1024);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/ok", exchange -> {
            byte[] body = "{\"keys\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/trickle", exchange -> {
            exchange.sendResponseHeaders(200, 0); // chunked
            OutputStream out = exchange.getResponseBody();
            try {
                for (int i = 0; i < 20; i++) {
                    out.write('x');
                    out.flush();
                    Thread.sleep(400);
                }
            } catch (InterruptedException | IOException e) {
                // client gave up
            }
            exchange.close();
        });
        server.createContext("/big", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(new byte[4096]);
            exchange.close();
        });
        server.createContext("/missing", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private URL url(String path) throws Exception {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path).toURL();
    }

    @Test
    @DisplayName("returns the body")
    void ok() throws Exception {
        assertThat(retriever.fetch(url("/ok"))).isEqualTo("{\"keys\":[]}");
    }

    @Test
    @DisplayName("a server sending one byte at a time (each read within the read timeout) fails at the deadline")
    void trickle() {
        long start = System.nanoTime();
        assertThatThrownBy(() -> retriever.fetch(url("/trickle"))).isInstanceOf(IOException.class)
                .hasMessageContaining("deadline");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2500));
    }

    @Test
    @DisplayName("a body over the size limit fails")
    void tooBig() {
        assertThatThrownBy(() -> retriever.fetch(url("/big"))).isInstanceOf(IOException.class)
                .hasMessageContaining("larger");
    }

    @Test
    @DisplayName("a status other than 200 fails")
    void notOk() {
        assertThatThrownBy(() -> retriever.fetch(url("/missing"))).isInstanceOf(IOException.class)
                .hasMessageContaining("404");
    }

    @Test
    @DisplayName("a server sending its headers one byte at a time fails at the deadline too")
    void trickledHeaders() throws Exception {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            Thread slow = new Thread(() -> {
                try (java.net.Socket client = socket.accept()) {
                    OutputStream out = client.getOutputStream();
                    for (byte b : "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n".getBytes(StandardCharsets.US_ASCII)) {
                        out.write(b);
                        out.flush();
                        Thread.sleep(400);
                    }
                } catch (Exception e) {
                    // client gave up
                }
            });
            slow.setDaemon(true);
            slow.start();
            URL url = URI.create("http://127.0.0.1:" + socket.getLocalPort() + "/certs").toURL();

            long start = System.nanoTime();
            assertThatThrownBy(() -> retriever.fetch(url)).isInstanceOf(IOException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2000));
        }
    }
}
