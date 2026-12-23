package com.cbpoc.system;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.cbpoc.platform.testsupport.KafkaContainers;
import com.cbpoc.platform.testsupport.PostgresContainers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import static org.awaitility.Awaitility.await;

/**
 * The packaged service jars as separate processes, on private containers and free ports. Uses the real init script and
 * the real Keycloak realm of docker/. Logs: system-tests/target/logs.
 */
final class Stack implements AutoCloseable {

    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();

    final PostgreSQLContainer postgres = PostgresContainers.newPostgres()
            .withUsername("postgres").withPassword("postgres")
            .withCopyFileToContainer(MountableFile.forHostPath(
                    ROOT.resolve("docker/postgres/init/01-roles-and-databases.sql")),
                    "/docker-entrypoint-initdb.d/01-roles-and-databases.sql");
    final KafkaContainer kafka = KafkaContainers.newKafka();
    final GenericContainer<?> keycloak = new GenericContainer<>("quay.io/keycloak/keycloak:26.0.7")
            .withCommand("start-dev", "--import-realm")
            .withCopyFileToContainer(MountableFile.forHostPath(ROOT.resolve("docker/keycloak/cbs-realm.json")),
                    "/opt/keycloak/data/import/cbs-realm.json")
            .withExposedPorts(8080)
            .waitingFor(Wait.forLogMessage(".*started in.*", 1).withStartupTimeout(Duration.ofMinutes(3)));

    private final Map<String, Integer> ports = new LinkedHashMap<>();
    private final Map<String, Process> processes = new LinkedHashMap<>();

    void start() {
        Startables.deepStart(postgres, kafka, keycloak).join();
        for (String service : List.of("ledger", "party", "account", "payment", "rail", "eod")) {
            ports.put(service, freePort());
        }
        ports.keySet().forEach(this::launch);
        ports.keySet().forEach(this::awaitReady);
    }

    String url(String service) {
        return "http://127.0.0.1:" + ports.get(service);
    }

    String realm() {
        return "http://" + keycloak.getHost() + ":" + keycloak.getMappedPort(8080) + "/realms/cbs";
    }

    JdbcTemplate db(String database) {
        return new JdbcTemplate(new DriverManagerDataSource(jdbcUrl(database), "postgres", "postgres"));
    }

    private String jdbcUrl(String database) {
        return "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/" + database;
    }

    /** Hard kill, as in a crash. */
    void kill(String service) {
        processes.remove(service).destroyForcibly().onExit().join();
    }

    void restart(String service) {
        launch(service);
        awaitReady(service);
    }

    private void launch(String service) {
        String module = switch (service) {
            case "rail" -> "rail-simulator";
            case "eod" -> "eod-recon-service";
            default -> service + "-service";
        };
        Path jar = ROOT.resolve(module + "/target/" + module + "-0.1.0-SNAPSHOT.jar");
        if (!Files.exists(jar)) {
            throw new IllegalStateException(jar + " is missing, run ./mvnw verify from the root");
        }
        var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m", "-jar", jar.toString(),
                "--server.port=" + ports.get(service),
                "--cbpoc.auth.token-uri=" + realm() + "/protocol/openid-connect/token",
                "--spring.security.oauth2.resourceserver.jwt.issuer-uri=" + realm(),
                "--spring.kafka.bootstrap-servers=" + kafka.getBootstrapServers(),
                "--cbpoc.ledger.base-url=" + url("ledger"),
                "--cbpoc.rail.base-url=" + url("rail"),
                "--cbpoc.payment.base-url=" + url("payment"),
                "--cbpoc.payment.lease-seconds=13",
                "--cbpoc.payment.recovery-after-seconds=2",
                "--cbpoc.rail.backoff-seconds=1,2,3"));
        if (!service.equals("rail")) {
            command.addAll(List.of("--spring.datasource.url=" + jdbcUrl(service),
                    "--spring.liquibase.user=postgres", "--spring.liquibase.password=postgres"));
        }
        try {
            Path logs = Files.createDirectories(Path.of("target/logs"));
            processes.put(service, new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(logs.resolve(service + ".log").toFile())).start());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void awaitReady(String service) {
        var health = RestClient.create(url(service));
        await(service + " ready").atMost(Duration.ofMinutes(2)).ignoreExceptions().until(() -> {
            if (!processes.get(service).isAlive()) {
                throw new AssertionError(service + " exited, see target/logs/" + service + ".log");
            }
            return health.get().uri("/actuator/health/readiness").retrieve().toBodilessEntity().getStatusCode()
                    .is2xxSuccessful();
        });
    }

    private static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        processes.values().forEach(Process::destroyForcibly);
        processes.values().forEach(p -> p.onExit().join());
        keycloak.stop();
        kafka.stop();
        postgres.stop();
    }
}
