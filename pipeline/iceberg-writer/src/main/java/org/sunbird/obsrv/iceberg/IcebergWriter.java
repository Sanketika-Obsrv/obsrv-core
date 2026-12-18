package org.sunbird.obsrv.iceberg;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigParseOptions;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.serialization.SimpleStringSchema;
import org.apache.flink.api.java.utils.ParameterTool;
import org.apache.flink.configuration.CheckpointingOptions;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.connector.base.DeliveryGuarantee;
import org.apache.flink.connector.kafka.sink.KafkaRecordSerializationSchema;
import org.apache.flink.connector.kafka.sink.KafkaSink;
import org.apache.flink.connector.kafka.source.KafkaSource;
import org.apache.flink.connector.kafka.source.enumerator.initializer.OffsetsInitializer;
import org.apache.flink.kafka.shaded.org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.runtime.typeutils.InternalTypeInfo;
import org.apache.flink.table.types.logical.RowType;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.Catalog;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.SupportsNamespaces;
import org.apache.iceberg.exceptions.AlreadyExistsException;
import org.apache.iceberg.flink.CatalogLoader;
import org.apache.iceberg.flink.FlinkSchemaUtil;
import org.apache.iceberg.flink.TableLoader;
import org.apache.iceberg.flink.sink.FlinkSink;

import java.io.Closeable;
import java.io.File;
import java.time.Duration;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class IcebergWriter {
    public static void main(String[] args) throws Exception {
        String path = ParameterTool.fromArgs(args).getRequired("config.file.path");
        Config config = ConfigFactory.parseFile(new File(path), ConfigParseOptions.defaults().setAllowMissing(false))
                .withFallback(ConfigFactory.parseResources("iceberg-writer.conf")).resolve();
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(checkpointConfig(config));
        wire(env, config);
        env.execute("Obsrv Iceberg writer");
    }

    static Configuration checkpointConfig(Config config) {
        Configuration flink = new Configuration();
        flink.set(CheckpointingOptions.CHECKPOINTING_INTERVAL, Duration.ofMillis(config.getLong("task.checkpointing.interval")));
        if (config.hasPath("job.enable.distributed.checkpointing") && config.getBoolean("job.enable.distributed.checkpointing")) {
            flink.set(CheckpointingOptions.CHECKPOINTS_DIRECTORY, config.getString("job.statebackend.base.url") + "/iceberg-writer");
            flink.set(CheckpointingOptions.MIN_PAUSE_BETWEEN_CHECKPOINTS, Duration.ofSeconds(config.getLong("task.checkpointing.pause.between.seconds")));
        }
        return flink;
    }

    static CatalogLoader catalogLoader(Config config) {
        Map<String, String> props = new HashMap<>();
        config.getConfig("iceberg.catalog.properties").entrySet().forEach(entry ->
                props.put(String.join(".", ConfigUtil.splitPath(entry.getKey())), String.valueOf(entry.getValue().unwrapped())));
        return CatalogLoader.custom("obsrv", props, new org.apache.hadoop.conf.Configuration(),
                config.getString("iceberg.catalog.implementation"));
    }

    static void wire(StreamExecutionEnvironment env, Config config) throws Exception {
        Namespace namespace = Namespace.of(config.getString("iceberg.namespace"));
        List<DatasetTable> datasets = DatasetTable.discover(config, namespace);
        if (datasets.isEmpty()) {
            throw new IllegalArgumentException("No live Iceberg datasources in the registry");
        }
        ZoneId zone = ZoneId.of(config.getString("iceberg.sync-timezone"));
        String failedTopic = config.getString("kafka.output.failed.topic");
        CatalogLoader loader = catalogLoader(config);
        Catalog catalog = loader.loadCatalog();
        try {
            SupportsNamespaces namespaces = (SupportsNamespaces) catalog;
            if (!namespaces.namespaceExists(namespace)) {
                try {
                    namespaces.createNamespace(namespace);
                } catch (AlreadyExistsException concurrentCreate) {
                    // A concurrent writer created the namespace.
                }
            }
            DataStream<String> failures = null;
            for (DatasetTable dataset : datasets) {
                if (dataset.topic.equals(failedTopic)) {
                    throw new IllegalArgumentException("The failure topic cannot be an input dataset");
                }
                DataStream<String> rejected = attachDataset(env, config, dataset, zone, catalog, loader);
                failures = failures == null ? rejected : failures.union(rejected);
            }
            failures.sinkTo(KafkaSink.<String>builder()
                    .setBootstrapServers(config.getString("kafka.producer.broker-servers"))
                    .setDeliveryGuarantee(DeliveryGuarantee.AT_LEAST_ONCE)
                    .setRecordSerializer(KafkaRecordSerializationSchema.builder().setTopic(failedTopic)
                            .setValueSerializationSchema(new SimpleStringSchema()).build()).build())
                    .uid("iceberg-rejected-records");
        } finally {
            if (catalog instanceof Closeable) {
                ((Closeable) catalog).close();
            }
        }
    }

    private static DataStream<String> attachDataset(StreamExecutionEnvironment env, Config config,
                                                     DatasetTable dataset, ZoneId zone, Catalog catalog, CatalogLoader loader) {
        Table table = dataset.open(catalog, zone);
        RowType rowType = FlinkSchemaUtil.convert(table.schema());
        KafkaSource<RoutedRecord> source = KafkaSource.<RoutedRecord>builder()
                .setBootstrapServers(config.getString("kafka.consumer.broker-servers"))
                .setGroupId(config.getString("kafka.groupId"))
                .setClientIdPrefix(config.getString("kafka.groupId") + "-" + dataset.topic)
                .setTopics(dataset.topic)
                .setProperty("isolation.level", "read_committed")
                .setStartingOffsets(OffsetsInitializer.committedOffsets(OffsetResetStrategy.EARLIEST))
                .setDeserializer(new RoutedRecord.Decoder()).build();
        SingleOutputStreamOperator<RowData> rows = env.fromSource(source, WatermarkStrategy.noWatermarks(), dataset.topic)
                .uid("source-" + dataset.topic)
                .process(new RoutedRowConverter(dataset.topic, dataset.keyPath, rowType, zone))
                .returns(InternalTypeInfo.of(rowType)).uid("convert-" + dataset.topic);
        FlinkSink.forRowData(rows).table(table).tableLoader(TableLoader.fromCatalog(loader, dataset.identifier))
                .upsert(false).uidPrefix("iceberg-" + dataset.topic).append();
        return rows.getSideOutput(RoutedRowConverter.FAILURES);
    }
}
