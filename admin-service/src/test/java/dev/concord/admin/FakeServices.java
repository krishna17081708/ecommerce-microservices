package dev.concord.admin;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One tiny HTTP server per service, answering the paths the admin service calls with whatever JSON a test put there.
 * {@link #down(String)} makes a service answer 503 everywhere, health included (like a service that is stopping).
 */
final class FakeServices {

    static final Set<String> NAMES = Set.of("order", "inventory", "payment", "notification", "auth", "gateway");

    private final Map<String, HttpServer> servers = new ConcurrentHashMap<>();
    private final Map<String, String> responses = new ConcurrentHashMap<>(); // "service path" -> JSON
    private final Set<String> down = ConcurrentHashMap.newKeySet();

    FakeServices() {
        for (String name : NAMES) {
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
                server.createContext("/", exchange -> {
                    String path = exchange.getRequestURI().getPath();
                    String body;
                    int status;
                    if (down.contains(name)) {
                        status = 503;
                        body = "{\"status\":\"DOWN\"}";
                    } else if (path.equals("/actuator/health")) {
                        status = 200;
                        body = "{\"status\":\"UP\"}";
                    } else {
                        body = responses.get(name + " " + path);
                        status = body == null ? 404 : 200;
                        if (body == null) {
                            body = "{\"status\":404}";
                        }
                    }
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
                server.start();
                servers.put(name, server);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    String url(String name) {
        return "http://localhost:" + servers.get(name).getAddress().getPort();
    }

    void put(String service, String path, String json) {
        responses.put(service + " " + path, json);
    }

    void down(String service) {
        down.add(service);
    }

    void reset() {
        responses.clear();
        down.clear();
    }

    void stop() {
        servers.values().forEach(s -> s.stop(0));
    }
}
