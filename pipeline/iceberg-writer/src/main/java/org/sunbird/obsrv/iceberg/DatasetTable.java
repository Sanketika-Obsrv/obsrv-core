package org.sunbird.obsrv.iceberg;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigRenderOptions;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.SchemaParser;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableProperties;
import org.apache.iceberg.catalog.Catalog;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.AlreadyExistsException;
import org.apache.iceberg.types.TypeUtil;
import org.apache.iceberg.types.Types;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class DatasetTable {
    static final String SYNC_DATE = "obsrv_sync_date";
    static final String SYNC_TIME = "obsrv_syncts";
    static final String BUSINESS_KEY = "obsrv_business_key";
    static final String PARTITION = "obsrv_kafka_partition";
    static final String OFFSET = "obsrv_kafka_offset";
    private static final String KEY_PROPERTY = "obsrv.business-key";
    private static final String ZONE_PROPERTY = "obsrv.sync-date.timezone";
    private static final String DATASET_PROPERTY = "obsrv.dataset-id";

    final String topic;
    final TableIdentifier identifier;
    final Schema schema;
    final String keyPath;

    private DatasetTable(String topic, Namespace namespace, Config spec, Config dedup) {
        this.topic = topic;
        identifier = TableIdentifier.of(namespace, spec.hasPath("table") ? spec.getString("table") : topic);
        boolean updates = spec.hasPath("accept_updates") && spec.getBoolean("accept_updates");
        keyPath = updates ? dedup.getString("dedup_key") : null;
        if (updates && (keyPath.isBlank() || (dedup.hasPath("drop_duplicates") && dedup.getBoolean("drop_duplicates")))) {
            throw new IllegalArgumentException(topic + " requires a business key and drop_duplicates=false to accept updates");
        }
        Schema fields = SchemaParser.fromJson(spec.getConfig("schema").root().render(ConfigRenderOptions.concise()));
        List<Types.NestedField> columns = new ArrayList<>(fields.columns());
        for (Types.NestedField field : columns) {
            if (Set.of(SYNC_TIME, SYNC_DATE, BUSINESS_KEY, PARTITION, OFFSET).contains(field.name())) {
                throw new IllegalArgumentException("Reserved Iceberg column: " + field.name());
            }
        }
        int id = fields.highestFieldId();
        columns.add(Types.NestedField.required(++id, SYNC_TIME, Types.LongType.get()));
        columns.add(Types.NestedField.required(++id, SYNC_DATE, Types.DateType.get()));
        columns.add(Types.NestedField.optional(++id, BUSINESS_KEY, Types.StringType.get()));
        columns.add(Types.NestedField.required(++id, PARTITION, Types.IntegerType.get()));
        columns.add(Types.NestedField.required(++id, OFFSET, Types.LongType.get()));
        schema = new Schema(columns);
    }

    static List<DatasetTable> discover(Config config, Namespace namespace) throws Exception {
        String query = "SELECT d.id, d.router_config->>'topic' AS topic, s.ingestion_spec, d.dedup_config FROM datasources s " +
                "JOIN datasets d ON d.id = s.dataset_id WHERE lower(s.type) = 'iceberg' " +
                "AND lower(s.status) = 'live' AND lower(d.status) = 'live' ORDER BY d.id";
        List<DatasetTable> tables = new ArrayList<>();
        Set<String> topics = new HashSet<>();
        Set<TableIdentifier> targets = new HashSet<>();
        try (Connection connection = DriverManager.getConnection(config.getString("registry.url"),
                config.getString("postgres.user"), config.getString("postgres.password"));
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(query)) {
            while (rows.next()) {
                String id = rows.getString("id");
                if (!id.equals(rows.getString("topic"))) {
                    throw new IllegalArgumentException("Expected the router topic to match dataset ID " + id);
                }
                String dedup = rows.getString("dedup_config");
                DatasetTable table = new DatasetTable(id, namespace,
                        ConfigFactory.parseString(rows.getString("ingestion_spec")),
                        dedup == null ? ConfigFactory.empty() : ConfigFactory.parseString(dedup));
                if (!topics.add(table.topic) || !targets.add(table.identifier)) {
                    throw new IllegalArgumentException("Expected one Iceberg table per dataset: " + table.identifier);
                }
                tables.add(table);
            }
        }
        return tables;
    }

    Table open(Catalog catalog, ZoneId zone) {
        String businessKey = keyPath == null ? "" : keyPath;
        if (!catalog.tableExists(identifier)) {
            try {
                catalog.createTable(identifier, schema, PartitionSpec.builderFor(schema).identity(SYNC_DATE).build(),
                        Map.of(TableProperties.FORMAT_VERSION, "2", TableProperties.DEFAULT_FILE_FORMAT, "parquet",
                                ZONE_PROPERTY, zone.getId(), DATASET_PROPERTY, topic, KEY_PROPERTY, businessKey));
            } catch (AlreadyExistsException concurrentCreate) {
                // The same checks below apply if another submission created the table first.
            }
        }
        Table table = catalog.loadTable(identifier);
        PartitionSpec expected = PartitionSpec.builderFor(table.schema()).identity(SYNC_DATE).build();
        if (!table.schema().sameSchema(TypeUtil.reassignIds(schema, table.schema()))
                || !expected.compatibleWith(table.spec())
                || !topic.equals(table.properties().get(DATASET_PROPERTY))
                || !businessKey.equals(table.properties().get(KEY_PROPERTY))
                || !zone.getId().equals(table.properties().get(ZONE_PROPERTY))) {
            throw new IllegalStateException("Registry schema, dataset, business key or sync-date partition differs from " + identifier);
        }
        return table;
    }
}
