# Store each accepted entry in its sync-date partition

Each enabled dataset has its own Iceberg table fed from its dataset-ID topic. The Flink writer appends each accepted entry to the day it synced into Obsrv, keeping daily writes aligned with the backup layout.

Append is the default. For datasets configured to accept updates, entries share the configured business key and the latest arrival is the current value. The table retains the versions, including updates on different days. The mechanism for selecting the current value at read time is deferred.
