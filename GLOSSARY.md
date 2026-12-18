# Obsrv ingestion

Obsrv processes incoming data according to the rules of the dataset it belongs to.

## Language

**Dataset**

A named collection of records with shared rules for extraction, validation, enrichment, transformation, and delivery.

**Dataset topic**

The delivery channel for a **dataset**’s processed records, identified by the dataset ID under the Obsrv sink naming convention.

**Sync time**

The time a particular record was synced into Obsrv. A later update to the same business key gets its own sync time. Children extracted from a **batch event** inherit the submission’s sync time.

**Event time**

The time an occurrence took place according to the source **dataset**.

**Business key**

The value identifying the same item across updates within a **dataset**.

**Batch event**

A submission that groups multiple records for one **dataset**. Individual records in a batch can have different processing outcomes.

**Routed event**

A record the pipeline has selected for delivery to its **dataset** destination after processing.

**System event**

A report about processing, such as a validation error or an extraction count. A single **batch event** can produce several system events.
