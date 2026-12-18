package org.sunbird.obsrv.iceberg;

import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.connector.kafka.source.reader.deserializer.KafkaRecordDeserializationSchema;
import org.apache.flink.kafka.shaded.org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.flink.util.Collector;

/** Keep the routed topic's source coordinates even for null or unparseable values. */
public class RoutedRecord {
    public int partition;
    public long offset;
    public byte[] value;

    public static class Decoder implements KafkaRecordDeserializationSchema<RoutedRecord> {
        @Override
        public void deserialize(ConsumerRecord<byte[], byte[]> record, Collector<RoutedRecord> out) {
            RoutedRecord input = new RoutedRecord();
            input.partition = record.partition();
            input.offset = record.offset();
            input.value = record.value();
            out.collect(input);
        }

        @Override
        public TypeInformation<RoutedRecord> getProducedType() {
            return TypeInformation.of(RoutedRecord.class);
        }
    }
}
