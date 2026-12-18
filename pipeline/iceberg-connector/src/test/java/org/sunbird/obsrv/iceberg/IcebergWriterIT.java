package org.sunbird.obsrv.iceberg;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;
import org.apache.flink.api.common.JobStatus;
import org.apache.flink.api.common.restartstrategy.RestartStrategies;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.core.execution.SavepointFormatType;
import org.apache.flink.kafka.shaded.org.apache.kafka.clients.admin.Admin;
import org.apache.flink.kafka.shaded.org.apache.kafka.clients.admin.NewTopic;
import org.apache.flink.kafka.shaded.org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.flink.kafka.shaded.org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.flink.kafka.shaded.org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.flink.kafka.shaded.org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.flink.kafka.shaded.org.apache.kafka.common.serialization.StringSerializer;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.StateRecoveryOptions;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.Catalog;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.data.IcebergGenerics;
import org.apache.iceberg.data.Record;
import org.apache.iceberg.io.CloseableIterable;
import org.junit.Before;
import org.junit.Rule;
import org.junit.rules.RuleChain;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.Closeable;
import java.net.URI;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.*;

public class IcebergWriterIT {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final long MIDNIGHT = Instant.parse("2026-12-14T18:30:00Z").toEpochMilli();
    private static final String FIELDS = "{\"type\":\"struct\",\"fields\":[" +
            "{\"id\":1,\"name\":\"order_id\",\"required\":true,\"type\":\"string\"}," +
            "{\"id\":2,\"name\":\"amount\",\"required\":true,\"type\":\"long\"}," +
            "{\"id\":3,\"name\":\"event_date\",\"required\":true,\"type\":\"date\"}]}";

    private final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17");
    private final KafkaContainer kafka = new KafkaContainer("apache/kafka:3.9.1");
    private final GenericContainer<?> s3 = new GenericContainer<>("pgsty/minio:RELEASE.2026-08-04T00-00-00Z")
            .withEnv("MINIO_ROOT_USER", "iceberg-test")
            .withEnv("MINIO_ROOT_PASSWORD", "iceberg-test-secret")
            .withCommand("server", "/data").withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));
    @Rule public RuleChain infrastructure = RuleChain.outerRule(pg).around(kafka).around(s3);
    private Config config;

    @Before
    public void createWarehouseAndRegistry() throws Exception {
        String endpoint = "http://" + s3.getHost() + ":" + s3.getMappedPort(9000);
        try (S3Client client = S3Client.builder().endpointOverride(URI.create(endpoint)).forcePathStyle(true)
                .region(Region.US_EAST_1).credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("iceberg-test", "iceberg-test-secret"))).build()) {
            client.createBucket(request -> request.bucket("obsrv-e2e"));
        }
        seedRegistry(pg);
        String brokers = kafka.getBootstrapServers();
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", brokers))) {
            List<NewTopic> topics = new ArrayList<>();
            for (String name : List.of("orders", "archive", "failed")) {
                topics.add(new NewTopic(name, 1, (short) 1));
            }
            admin.createTopics(topics).all().get(20, TimeUnit.SECONDS);
        }
        config = config(pg, endpoint, brokers);
    }

    private KafkaProducer<String, String> producer() {
        return new KafkaProducer<>(Map.of("bootstrap.servers", kafka.getBootstrapServers()),
                new StringSerializer(), new StringSerializer());
    }

    private KafkaConsumer<String, String> failureConsumer() {
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                Map.of("bootstrap.servers", kafka.getBootstrapServers(), "group.id", "assertions", "auto.offset.reset", "earliest"),
                new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of("failed"));
        return consumer;
    }

    @Test(timeout = 240000)
    public void appendsRoutedEventsToS3AndRestoresFromSavepoint() throws Exception {
        try (KafkaProducer<String, String> producer = producer();
             KafkaConsumer<String, String> consumer = failureConsumer()) {
            send(producer, "orders", event(MIDNIGHT - 2, 90));
            send(producer, "orders", event(MIDNIGHT - 1, 100));
            send(producer, "orders", "{oops");
            send(producer, "orders", event(MIDNIGHT, 120));
            send(producer, "archive", event(MIDNIGHT, 1));

            JobClient job = startWriter(config, null);
            Catalog catalog = IcebergWriter.catalogLoader(config).loadCatalog();
            try {
                Table orders = catalog.loadTable(TableIdentifier.of("obsrv", "orders"));
                Table archive = catalog.loadTable(TableIdentifier.of("obsrv", "archive"));
                List<Record> rows = awaitRows(orders, 3, job);
                Set<List<Object>> values = new HashSet<>();
                for (Record row : rows) {
                    assertEquals(LocalDate.of(2020, 1, 1), row.getField("event_date"));
                    values.add(List.of(row.getField("amount"), row.getField(DatasetTable.SYNC_TIME),
                            row.getField(DatasetTable.SYNC_DATE), row.getField(DatasetTable.OFFSET)));
                    assertEquals("T7", row.getField(DatasetTable.BUSINESS_KEY).toString());
                }
                LocalDate monday = LocalDate.parse("2026-12-14");
                assertEquals(Set.of(List.of(90L, MIDNIGHT - 2, monday, 0L),
                        List.of(100L, MIDNIGHT - 1, monday, 1L),
                        List.of(120L, MIDNIGHT, monday.plusDays(1), 3L)), values);
                Set<Integer> partitions = new HashSet<>();
                try (CloseableIterable<FileScanTask> files = orders.newScan().planFiles()) {
                    for (FileScanTask file : files) {
                        assertTrue(file.file().location().startsWith("s3://obsrv-e2e/"));
                        partitions.add(file.file().partition().get(0, Integer.class));
                    }
                }
                assertEquals(Set.of((int) monday.toEpochDay(), (int) monday.plusDays(1).toEpochDay()), partitions);
                assertNull(awaitRows(archive, 1, job).get(0).getField(DatasetTable.BUSINESS_KEY));
                Config failure = awaitFailure(consumer);
                assertEquals("orders", failure.getString("dataset"));
                assertEquals(0, failure.getInt("partition"));
                assertEquals("iceberg-writer", failure.getString("stage"));
                Instant.parse(failure.getString("failed_at"));
                assertEquals(2L, failure.getLong("offset"));
                assertEquals("Invalid JSON", failure.getString("reason"));

                String savepoint = job.stopWithSavepoint(false, temporary.newFolder("savepoints").toURI().toString(),
                        SavepointFormatType.CANONICAL).get(40, TimeUnit.SECONDS);
                send(producer, "orders", event(MIDNIGHT + 1, 125));
                job = startWriter(config, savepoint);
                List<Record> restored = awaitRows(orders, 4, job);
                assertTrue(restored.stream().anyMatch(row -> Long.valueOf(4).equals(row.getField(DatasetTable.OFFSET))
                        && Long.valueOf(125).equals(row.getField("amount"))));
            } finally {
                try {
                    if (!job.getJobStatus().get().isGloballyTerminalState()) {
                        job.cancel().get(30, TimeUnit.SECONDS);
                    }
                } finally {
                    ((Closeable) catalog).close();
                }
            }
        }
    }

    @Test(timeout = 240000)
    public void commitsPendingRecordsWhenObjectStorageReturns() throws Exception {
        try (KafkaProducer<String, String> producer = producer();
             KafkaConsumer<String, String> consumer = failureConsumer()) {
            // Leave time to pause storage before the first periodic checkpoint.
            Config slowerCheckpoints = config.withValue("task.checkpointing.interval", ConfigValueFactory.fromAnyRef(30000));
            JobClient job = startWriter(slowerCheckpoints, null);
            Catalog catalog = IcebergWriter.catalogLoader(config).loadCatalog();
            try (Closeable ignored = (Closeable) catalog) {
                Table orders = catalog.loadTable(TableIdentifier.of("obsrv", "orders"));
                send(producer, "orders", event(MIDNIGHT, 1));
                send(producer, "orders", event(MIDNIGHT + 1, 2));
                send(producer, "orders", event(MIDNIGHT + 2, 3));
                // A failed record on the same partition confirms the preceding rows reached the writer.
                send(producer, "orders", "{marker");
                assertEquals(3L, awaitFailure(consumer).getLong("offset"));
                orders.refresh();
                assertNull(orders.currentSnapshot());
                String path = temporary.newFolder("outage-savepoint").toURI().toString();
                CompletableFuture<String> savepoint;
                s3.getDockerClient().pauseContainerCmd(s3.getContainerId()).exec();
                try {
                    savepoint = job.triggerSavepoint(path, SavepointFormatType.CANONICAL);
                    assertThrows(TimeoutException.class, () -> savepoint.get(4, TimeUnit.SECONDS));
                } finally {
                    s3.getDockerClient().unpauseContainerCmd(s3.getContainerId()).exec();
                }
                savepoint.get(45, TimeUnit.SECONDS);
                Set<List<Object>> committed = new HashSet<>();
                for (Record row : awaitRows(orders, 3, job)) {
                    committed.add(List.of(row.getField(DatasetTable.OFFSET), row.getField("amount")));
                }
                assertEquals(Set.of(List.of(0L, 1L), List.of(1L, 2L), List.of(2L, 3L)), committed);
            } finally {
                job.cancel().get(30, TimeUnit.SECONDS);
            }
        }
    }

    private static Config awaitFailure(KafkaConsumer<String, String> consumer) {
        Instant deadline = Instant.now().plusSeconds(45);
        while (Instant.now().isBefore(deadline)) {
            var records = consumer.poll(Duration.ofSeconds(1));
            if (!records.isEmpty()) {
                return ConfigFactory.parseString(records.iterator().next().value());
            }
        }
        throw new AssertionError("Timed out waiting for a rejected record");
    }

    private static String event(long timestamp, int amount) {
        return "{\"order_id\":\"T7\",\"event_date\":\"2020-01-01\",\"amount\":" + amount + ",\"obsrv_meta\":{\"syncts\":" + timestamp + "}}";
    }

    private static void send(KafkaProducer<String, String> producer, String topic, String value) throws Exception {
        producer.send(new ProducerRecord<>(topic, value)).get(10, TimeUnit.SECONDS);
    }

    private static JobClient startWriter(Config config, String savepoint) throws Exception {
        Configuration settings = IcebergWriter.checkpointConfig(config);
        if (savepoint != null) {
            settings.set(StateRecoveryOptions.SAVEPOINT_PATH, savepoint);
        }
        StreamExecutionEnvironment env = StreamExecutionEnvironment.createLocalEnvironment(1, settings);
        env.setRestartStrategy(RestartStrategies.noRestart());
        IcebergWriter.wire(env, config);
        return env.executeAsync("iceberg-e2e");
    }

    private static List<Record> awaitRows(Table table, int count, JobClient job) throws Exception {
        Instant deadline = Instant.now().plusSeconds(45);
        while (Instant.now().isBefore(deadline)) {
            if (job.getJobStatus().get() == JobStatus.FAILED) {
                job.getJobExecutionResult().get();
            }
            table.refresh();
            List<Record> result = new ArrayList<>();
            try (CloseableIterable<Record> rows = IcebergGenerics.read(table).build()) {
                rows.forEach(result::add);
            }
            if (result.size() >= count) {
                assertEquals(count, result.size());
                return result;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Timed out waiting for " + count + " rows in " + table.name());
    }

    private static Config config(PostgreSQLContainer<?> pg, String endpoint, String brokers) {
        Map<String, Object> properties = new HashMap<>();
        properties.put("task.checkpointing.interval", 1000);
        properties.put("registry.url", pg.getJdbcUrl());
        properties.put("postgres.user", pg.getUsername());
        properties.put("postgres.password", pg.getPassword());
        properties.put("kafka.consumer.broker-servers", brokers);
        properties.put("kafka.producer.broker-servers", brokers);
        properties.put("iceberg.catalog.implementation", "org.apache.iceberg.jdbc.JdbcCatalog");
        String prefix = "iceberg.catalog.properties.";
        properties.put(prefix + "uri", pg.getJdbcUrl());
        properties.put(prefix + "jdbc.user", pg.getUsername());
        properties.put(prefix + "jdbc.password", pg.getPassword());
        properties.put(prefix + "warehouse", "s3://obsrv-e2e/warehouse");
        properties.put(prefix + "client.region", "us-east-1");
        properties.put(prefix + "s3.endpoint", endpoint);
        properties.put(prefix + "s3.path-style-access", "true");
        properties.put(prefix + "s3.access-key-id", "iceberg-test");
        properties.put(prefix + "s3.secret-access-key", "iceberg-test-secret");
        return ConfigFactory.parseMap(properties).withFallback(ConfigFactory.parseResources("iceberg-writer.conf")).resolve();
    }

    private static void seedRegistry(PostgreSQLContainer<?> pg) throws Exception {
        try (Connection connection = pg.createConnection(""); Statement sql = connection.createStatement()) {
            sql.execute(Files.readString(Path.of("../../dataset-registry/src/main/resources/dataset-registry.sql")));
            for (String id : List.of("orders", "archive")) {
                try (PreparedStatement dataset = connection.prepareStatement("INSERT INTO datasets " +
                        "(id, type, dedup_config, router_config, dataset_config, status, created_by, updated_by, created_date, updated_date) " +
                        "VALUES (?, 'event', '{\"dedup_key\":\"order_id\",\"drop_duplicates\":false}', json_build_object('topic', ?::text), '{}', 'Live', 'test', 'test', now(), now())");
                     PreparedStatement datasource = connection.prepareStatement("INSERT INTO datasources " +
                             "(datasource, dataset_id, type, ingestion_spec, datasource_ref, backup_config, status, created_by, updated_by, created_date, updated_date) " +
                             "VALUES (?, ?, 'iceberg', ?::json, '', '{}', 'Live', 'test', 'test', now(), now())")) {
                    dataset.setString(1, id);
                    dataset.setString(2, id);
                    dataset.executeUpdate();
                    datasource.setString(1, id);
                    datasource.setString(2, id);
                    datasource.setString(3, "{\"schema\":" + FIELDS + (id.equals("orders") ? ",\"accept_updates\":true" : "") + "}");
                    datasource.executeUpdate();
                }
            }
        }
    }
}
