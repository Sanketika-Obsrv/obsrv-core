# Iceberg writer

The Flink writer consumes routed JSON from each enabled dataset’s Kafka topic and appends Parquet rows to its own Iceberg v2 table. It discovers datasets at job startup. Restart from a savepoint to pick up a new dataset. The writer retains every accepted update, including multiple updates to the same business key in a single day.

## Register a dataset

Use a live datasource of type `iceberg` attached to a live dataset whose router topic equals its ID. Set the datasource’s `ingestion_spec` to an Iceberg struct schema describing the routed business fields. The writer creates the namespace and table on first use. The optional `table` setting defaults to the dataset ID.

```json
{
  "table": "orders",
  "accept_updates": true,
  "schema": {
    "type": "struct",
    "fields": [
      {"id": 1, "name": "order_id", "required": true, "type": "string"},
      {"id": 2, "name": "amount", "required": true, "type": "decimal(18,2)"}
    ]
  }
}
```

`accept_updates` defaults to false. When true, configure the dataset with `dedup_config.dedup_key` (for example `order_id`) and `drop_duplicates=false`. Otherwise Obsrv’s upstream filter can discard a later version before it reaches the sink. Dotted paths to nested keys follow the event deduplicator’s convention, including array indexes such as `items.0.id`.

The schema projects named fields from the routed JSON. Nested structs, arrays and string-keyed maps use their Iceberg schema definitions. The writer adds these reserved columns.

| Column | Stored value |
| --- | --- |
| `obsrv_syncts` | Full sync time in epoch milliseconds from `obsrv_meta.syncts` |
| `obsrv_sync_date` | Local calendar date of that instant, used as the daily partition |
| `obsrv_business_key` | Configured key as text for update-enabled datasets |
| `obsrv_kafka_partition`, `obsrv_kafka_offset` | Position in the dataset’s routed topic |

Configure `iceberg.sync-timezone` to match the backup day boundary. It defaults to Asia/Kolkata. Changing the schema, timezone, or business-key contract requires a coordinated table migration. A plain scan returns the accepted history. Republishing an event to Kafka gives it a new offset and appends another row. Selecting the latest version is deferred. When two updates have the same sync timestamp, Kafka offsets order them only within their original partition.

## Run the job

Use the `iceberg-connector-image` Docker target. The image includes the job in `/opt/flink/usrlib` and the Kafka connector, Iceberg runtime and S3 client in `/opt/flink/lib`. For a local Flink 1.20.5 distribution, package the module and install the contents of `target/dependency/` into the distribution’s `lib/` before starting the cluster.

The job takes a HOCON file. Include the deployment’s base configuration for Kafka, PostgreSQL and checkpoint settings. Configure the Iceberg catalog properties for the warehouse. The following configuration uses a REST catalog.

```hocon
include required(file("/data/flink/conf/baseconfig.conf"))
kafka.groupId = "iceberg-writer"
iceberg.catalog.properties {
  uri = "https://catalog.example.org"
  warehouse = "obsrv"
}
```

The default catalog is REST with S3FileIO. The AWS SDK obtains object-store credentials from the deployment’s provider chain. For S3-compatible services, set `"s3.endpoint"`, `"s3.path-style-access"` and `"client.region"` under `iceberg.catalog.properties`. The test exercises a PostgreSQL JDBC Iceberg catalog with MinIO.

```sh
flink run -c org.sunbird.obsrv.iceberg.IcebergWriter \
  /opt/flink/usrlib/iceberg-connector-1.0.0.jar \
  --config.file.path /data/flink/conf/iceberg.conf
```

Malformed records go to `kafka.output.failed.topic` with dataset, routed partition and offset, failure time, stage and reason. The next valid record can proceed. Use the dataset, partition and offset to look up the original bytes while Kafka retains them. Those three values also identify duplicate failure messages after a retry. Checkpoint and Iceberg commit failures propagate to Flink for recovery. The upstream Kafka handoff is also at-least-once.

## Verify

Run the connector suite with JDK 11 and Docker available.

```sh
mvn -pl pipeline/iceberg-connector -Pe2e verify
```

The end-to-end tests start Kafka, PostgreSQL, MinIO and a local Flink cluster. They read committed Iceberg rows, check partitions across midnight, find a malformed record by its Kafka offset, restore from a savepoint and interrupt object storage during a commit.
