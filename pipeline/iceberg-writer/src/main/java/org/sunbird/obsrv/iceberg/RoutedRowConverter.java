package org.sunbird.obsrv.iceberg;

import org.apache.flink.configuration.Configuration;
import org.apache.flink.formats.common.TimestampFormat;
import org.apache.flink.formats.json.JsonToRowDataConverters;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.core.JsonPointer;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.DeserializationFeature;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.streaming.api.functions.ProcessFunction;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.util.Collector;
import org.apache.flink.util.OutputTag;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;

final class RoutedRowConverter extends ProcessFunction<RoutedRecord, RowData> {
    static final OutputTag<String> FAILURES = new OutputTag<String>("iceberg-rejected") {};
    private final String dataset;
    private final String keyPath;
    private final RowType rowType;
    private final ZoneId zone;
    private transient JsonPointer keyPointer;
    private transient ObjectMapper mapper;
    private transient JsonToRowDataConverters.JsonToRowDataConverter convert;

    RoutedRowConverter(String dataset, String keyPath, RowType rowType, ZoneId zone) {
        this.dataset = dataset;
        this.keyPath = keyPath;
        this.rowType = rowType;
        this.zone = zone;
    }

    @Override
    public void open(Configuration parameters) {
        mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        if (keyPath != null) {
            keyPointer = JsonPointer.compile("/" + keyPath.replace('.', '/'));
        }
        convert = new JsonToRowDataConverters(false, false, TimestampFormat.ISO_8601).createRowConverter(rowType);
    }

    @Override
    public void processElement(RoutedRecord input, Context context, Collector<RowData> output) throws Exception {
        RowData row;
        try {
            row = toRow(input);
        } catch (IOException | RuntimeException ex) {
            ObjectNode failure = mapper.createObjectNode();
            failure.put("dataset", dataset);
            failure.put("failed_at", Instant.now().toString());
            failure.put("stage", "iceberg-writer");
            failure.put("partition", input.partition);
            failure.put("offset", input.offset);
            String message = ex instanceof JsonProcessingException ? "Invalid JSON" : ex.getMessage();
            failure.put("reason", message == null ? "Invalid field value" : message.substring(0, Math.min(message.length(), 512)));
            context.output(FAILURES, failure.toString());
            return;
        }
        // Downstream and storage exceptions must fail the checkpoint.
        output.collect(row);
    }

    RowData toRow(RoutedRecord input) throws IOException {
        JsonNode json = input.value == null ? null : mapper.readTree(input.value);
        if (json == null || !json.isObject()) {
            throw new IllegalArgumentException("Expected a JSON object");
        }
        ObjectNode event = (ObjectNode) json;
        JsonNode timestamp = event.path("obsrv_meta").path("syncts");
        if (!timestamp.isIntegralNumber() || !timestamp.canConvertToLong()) {
            throw new IllegalArgumentException("Expected obsrv_meta.syncts in epoch milliseconds");
        }
        if (keyPointer != null) {
            JsonNode key = event.at(keyPointer);
            if (!(key.isNumber() || key.isTextual()) || key.asText().isBlank()) {
                throw new IllegalArgumentException("Missing or invalid business key: " + keyPath);
            }
            event.put(DatasetTable.BUSINESS_KEY, key.asText());
        } else {
            event.putNull(DatasetTable.BUSINESS_KEY);
        }
        long millis = timestamp.longValue();
        event.put(DatasetTable.SYNC_TIME, millis);
        event.put(DatasetTable.SYNC_DATE, Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toString());
        event.put(DatasetTable.PARTITION, input.partition);
        event.put(DatasetTable.OFFSET, input.offset);
        JsonFieldValidation.validate(event, rowType, "$");
        return (RowData) convert.convert(event);
    }
}
