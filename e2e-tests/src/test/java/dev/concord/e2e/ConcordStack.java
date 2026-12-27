package dev.concord.e2e;

import dev.concord.events.Topics;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The whole system for one test run: MySQL and Kafka in containers, the five services and the gateway as real processes
 * ({@code java -jar <service>.jar}), each with its own application.yml, Flyway migrations, demo seed data and MySQL
 * user — exactly what runs in production, only pointed at the containers.
 *
 * <p>Why processes and not three Spring contexts in this JVM: all three jars contain {@code application.yml} and
 * {@code db/migration/V1__…}, which would collide on one classpath.
 */
final class ConcordStack implements AutoCloseable {

    private static final String DB_PASSWORD = "e2e-service-password";
    /** Short so the timeout test doesn't wait 2 minutes; still far above a normal saga (~1-2 s). */
    static final Duration ORDER_TIMEOUT = Duration.ofSeconds(15);
    /** This stack's order timeout: {@link #ORDER_TIMEOUT} unless a test needs orders to outlive a restart. */
    final Duration orderTimeout;

    ConcordStack() {
        this(ORDER_TIMEOUT);
    }

    ConcordStack(Duration orderTimeout) {
        this.orderTimeout = orderTimeout;
    }

    final MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            // the project's own init script: one database and one user per service (decision D8)
            .withCopyFileToContainer(
                    MountableFile.forHostPath(root().resolve("infra/mysql/init/01-create-databases.sh"), 0755),
                    "/docker-entrypoint-initdb.d/01-create-databases.sh")
            .withEnv("SERVICE_DB_PASSWORD", DB_PASSWORD);
    final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.4.0");

    private final Map<String, Process> processes = new LinkedHashMap<>();
    private final Map<String, List<String>> commands = new LinkedHashMap<>();
    final int orderPort = freePort();
    final int inventoryPort = freePort();
    final int paymentPort = freePort();
    final int notificationPort = freePort();
    final int authPort = freePort();
    final int gatewayPort = freePort();
    final int adminPort = freePort();
    /** Short in the e2e run so the dashboard's consistency report judges orders a few seconds after they settle. */
    static final Duration SETTLE_GRACE = Duration.ofSeconds(3);

    void start() throws Exception {
        mysql.start();
        kafka.start();
        createTopics();
        start("inventory-service", inventoryPort, "inventory_db");
        start("payment-service", paymentPort, "payment_db");
        start("notification-service", notificationPort, "notification_db");
        start("auth-service", authPort, "auth_db");
        start("order-service", orderPort, "order_db",
                "--concord.inventory.base-url=http://localhost:" + inventoryPort,
                "--concord.order.timeout.pending-timeout=" + orderTimeout.toSeconds() + "s",
                "--concord.order.timeout.check-interval-ms=1000");
        // M9: the admin service reads every topic into its own event log and asks each service's /admin views
        start("admin-service", adminPort, "admin_db",
                "--ORDER_URL=http://localhost:" + orderPort,
                "--INVENTORY_URL=http://localhost:" + inventoryPort,
                "--PAYMENT_URL=http://localhost:" + paymentPort,
                "--NOTIFICATION_URL=http://localhost:" + notificationPort,
                "--AUTH_URL=http://localhost:" + authPort,
                "--GATEWAY_URL=http://localhost:" + gatewayPort,
                "--ORDER_TIMEOUT=" + orderTimeout.toSeconds() + "s",
                "--concord.admin.settle-grace=" + SETTLE_GRACE.toSeconds() + "s");
        // the gateway has no database and no Kafka: only where each service lives
        startProcess("gateway", gatewayPort, List.of(
                "--ADMIN_URL=http://localhost:" + adminPort,
                "--AUTH_URL=http://localhost:" + authPort,
                "--ORDER_URL=http://localhost:" + orderPort,
                "--INVENTORY_URL=http://localhost:" + inventoryPort,
                "--PAYMENT_URL=http://localhost:" + paymentPort,
                "--NOTIFICATION_URL=http://localhost:" + notificationPort));
        for (int port : List.of(inventoryPort, paymentPort, notificationPort, authPort, orderPort, adminPort, gatewayPort)) {
            awaitHealthy(port);
        }
    }

    /** Same topics as infra/kafka/create-topics.sh: 3 partitions each, plus the dead-letter topics. */
    private void createTopics() throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(
                    new NewTopic(Topics.ORDER_EVENTS, 3, (short) 1),
                    new NewTopic(Topics.INVENTORY_EVENTS, 3, (short) 1),
                    new NewTopic(Topics.PAYMENT_EVENTS, 3, (short) 1),
                    new NewTopic(Topics.AUTH_EVENTS, 3, (short) 1),
                    new NewTopic(Topics.ORDER_EVENTS + ".DLT", 3, (short) 1),
                    new NewTopic(Topics.INVENTORY_EVENTS + ".DLT", 3, (short) 1),
                    new NewTopic(Topics.PAYMENT_EVENTS + ".DLT", 3, (short) 1),
                    new NewTopic(Topics.AUTH_EVENTS + ".DLT", 3, (short) 1))).all().get();
        }
    }

    private void start(String service, int port, String database, String... extraArgs) throws IOException {
        List<String> args = new ArrayList<>(List.of(
                "--spring.datasource.url=jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/" + database,
                "--spring.datasource.password=" + DB_PASSWORD,
                "--spring.kafka.bootstrap-servers=" + kafka.getBootstrapServers(),
                // A killed consumer never says goodbye; Kafka drops it from the group only when its session expires
                // (default 45 s), and a restarted one waits for that. 6 s (the broker's minimum) keeps crash tests
                // short. Cost in production: a GC pause or network blip longer than this triggers a rebalance.
                "--spring.kafka.consumer.properties.session.timeout.ms=6000",
                "--spring.kafka.consumer.properties.heartbeat.interval.ms=2000"));
        args.addAll(List.of(extraArgs));
        startProcess(service, port, args);
    }

    private void startProcess(String service, int port, List<String> args) throws IOException {
        Path jar = root().resolve(service + "/target/" + service + "-" + System.getProperty("concord.version") + ".jar");
        if (!Files.exists(jar)) {
            throw new IllegalStateException(jar + " not found: build it first (./mvnw verify builds everything)");
        }
        Files.createDirectories(Path.of("target", "e2e-logs"));
        List<String> command = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElse("java"),
                "-Xmx256m",
                "-jar", jar.toString(),
                "--server.port=" + port));
        command.addAll(args);
        commands.put(service, command);
        launch(service);
    }

    private void launch(String service, String... overrides) throws IOException {
        // An override replaces the argument with the same "--key=" instead of being appended: Spring Boot joins
        // repeated command-line options into one comma-separated value, so "--x=a --x=b" would mean x = "a,b".
        List<String> command = new ArrayList<>(commands.get(service));
        for (String override : overrides) {
            String key = override.substring(0, override.indexOf('=') + 1);
            command.removeIf(arg -> arg.startsWith(key));
            command.add(override);
        }
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(Path.of("target", "e2e-logs", service + ".log").toFile()))
                .start();
        processes.put(service, process);
    }

    /** Stops one service as abruptly as a crash (the process is killed, no graceful shutdown). */
    void kill(String service) throws InterruptedException {
        Process process = processes.get(service);
        process.destroyForcibly();
        process.waitFor();
    }

    /** Starts a killed service again with the same settings and waits until it is healthy. */
    void restart(String service, int port) throws Exception {
        awaitPortFree(port);
        launch(service);
        awaitHealthy(port);
    }

    /**
     * Starts a killed service again with some settings changed for this run only (e.g. {@code
     * --concord.outbox.scheduler-enabled=false}); a later {@link #restart(String, int)} uses the original settings.
     */
    void restartWith(String service, int port, String... overrides) throws Exception {
        awaitPortFree(port);
        launch(service, overrides);
        awaitHealthy(port);
    }

    /** A root connection to the MySQL container, for whole-database snapshots (tests only). */
    Connection rootConnection() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/", "root", mysql.getPassword());
    }

    /**
     * On Windows a killed process's listening port is not always free the moment {@code waitFor()} returns, and the
     * restarted service then fails with "Port … already in use" (seen once in M8.5). Wait until we can bind it.
     */
    private static void awaitPortFree(int port) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            try (ServerSocket probe = new ServerSocket(port)) {
                return;
            } catch (IOException stillHeld) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("Port " + port + " still in use 30 s after the service was killed");
                }
                Thread.sleep(250);
            }
        }
    }

    private void awaitHealthy(int port) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        long deadline = System.currentTimeMillis() + 180_000;
        while (System.currentTimeMillis() < deadline) {
            for (Process p : processes.values()) {
                if (!p.isAlive()) {
                    throw new IllegalStateException("A service exited during startup; see e2e-tests/target/e2e-logs");
                }
            }
            try {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/actuator/health")).timeout(Duration.ofSeconds(2))
                        .build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 && response.body().contains("UP")) {
                    return;
                }
            } catch (IOException notYet) {
                // still starting
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("Service on port " + port + " did not become healthy in time");
    }

    @Override
    public void close() {
        processes.values().forEach(Process::destroy);
        kafka.stop();
        mysql.stop();
    }

    static Path root() {
        return Path.of(System.getProperty("concord.root", "..")).toAbsolutePath().normalize();
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
