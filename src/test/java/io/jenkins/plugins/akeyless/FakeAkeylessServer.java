package io.jenkins.plugins.akeyless;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** Minimal local stand-in for the Akeyless API: answers fixed or computed JSON per endpoint and records calls. */
public final class FakeAkeylessServer implements AutoCloseable {

    private final HttpServer server;
    private final List<String> calls = new CopyOnWriteArrayList<>();

    public FakeAkeylessServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Endpoint paths that were called, in order, e.g. {@code /describe-item}. */
    public List<String> calls() {
        return calls;
    }

    public long callCount(String path) {
        return calls.stream().filter(path::equals).count();
    }

    public FakeAkeylessServer json(String path, String responseJson) {
        return route(path, "application/json", body -> responseJson);
    }

    /** @param response receives the request body and returns the response body */
    public FakeAkeylessServer route(String path, String contentType, Function<String, String> response) {
        server.createContext(path, ex -> {
            String requestBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(path);
            respond(ex, contentType, response.apply(requestBody));
        });
        return this;
    }

    private static void respond(HttpExchange ex, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", contentType);
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
