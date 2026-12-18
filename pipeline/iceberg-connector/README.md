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

Use the `iceberg-connector-image` Docker target. The image includes the job in `/opt/flink/usrlib` and the Kafka connector, Iceberg runtime and both the S3 and GCS clients in `/opt/flink/lib`. For a local Flink 1.20.5 distribution, package the module and install the contents of `target/dependency/` into the distribution’s `lib/` before starting the cluster.

The job takes a HOCON file. Include the deployment’s base configuration for Kafka, PostgreSQL and checkpoint settings. Configure the Iceberg catalog properties for the warehouse. The following configuration uses a REST catalog.

```hocon
include required(file("/data/flink/conf/baseconfig.conf"))
kafka.groupId = "iceberg-writer"
iceberg.catalog.properties {
  uri = "https://catalog.example.org"
  warehouse = "obsrv"
}
```

### Choose warehouse storage

The catalog decides where a table lives. The writer uses Iceberg’s `ResolvingFileIO` to select a client from each file’s URI. For a REST catalog, configure the storage location on the catalog server and use the warehouse name it expects. For a JDBC catalog, set `iceberg.catalog.properties.warehouse` directly to the storage URI. [Iceberg FileIO](https://iceberg.apache.org/javadoc/1.10.2/org/apache/iceberg/io/ResolvingFileIO.html)

| Storage | Example table warehouse | Writer configuration |
| --- | --- | --- |
| Amazon S3 | `s3://analytics-prod/warehouse` | Use the workload’s AWS credentials and bucket region. [Iceberg AWS configuration](https://iceberg.apache.org/docs/1.10.2/aws/) |
| Garage | `s3://obsrv/warehouse` | Set the S3 endpoint, Garage region and path-style access as shown below. Give the writer a Garage key with read and write access to the bucket. [Garage S3 configuration](https://garagehq.deuxfleurs.fr/documentation/quick-start/) |
| Google Cloud Storage | `gs://analytics-prod/warehouse` | Give the Flink workload access to the bucket using Application Default Credentials. [Google authentication](https://cloud.google.com/docs/authentication/application-default-credentials) |

For Garage, add these properties to the job configuration and supply the key through the AWS credential provider chain, for example with `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` on the Flink deployment. Match the region to Garage’s `s3_region`.

```hocon
iceberg.catalog.properties {
  "s3.endpoint" = "https://garage.example.org"
  "client.region" = "garage"
  "s3.path-style-access" = true
  "s3.checksum-enabled" = true
}
```

On Flink processes writing to Garage, set `AWS_REQUEST_CHECKSUM_CALCULATION=WHEN_REQUIRED`. The bundled AWS SDK otherwise sends an optional streaming checksum that Garage 2.6 rejects on upload. The Iceberg checksum setting above supplies Content-MD5. For Amazon S3, keep the AWS SDK's default checksum behavior. [AWS SDK checksum settings](https://docs.aws.amazon.com/sdkref/latest/guide/feature-dataintegrity.html)

For another storage service with an Iceberg-compatible `FileIO`, install its implementation and client dependencies in the Flink image and set `iceberg.catalog.properties.io-impl` to the implementation class. Flink checkpoint storage is configured separately from the Iceberg warehouse.

### Submit the job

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

The end-to-end tests run against Garage over S3 and against a GCS API emulator using the native GCS client. Each run starts Kafka, PostgreSQL and a local Flink cluster, reads committed Iceberg rows, verifies daily partitions and rejected Kafka offsets, restores from a savepoint and interrupts storage during a write.
