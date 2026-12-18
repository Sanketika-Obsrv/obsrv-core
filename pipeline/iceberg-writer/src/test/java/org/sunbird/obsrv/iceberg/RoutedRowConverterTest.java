package org.sunbird.obsrv.iceberg;

import org.apache.flink.configuration.Configuration;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.types.logical.BigIntType;
import org.apache.flink.table.types.logical.BooleanType;
import org.apache.flink.table.types.logical.DecimalType;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.table.types.logical.VarCharType;
import org.junit.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;

import static org.junit.Assert.*;

public class RoutedRowConverterTest {
    private static final RowType TYPE = RowType.of(new LogicalType[] {
            new BigIntType(false), new BooleanType(false), new DecimalType(false, 25, 2),
            RowType.of(new LogicalType[]{new BigIntType(false)}, new String[]{"count"}), new VarCharType()
    }, new String[]{"amount", "paid", "total", "details", DatasetTable.BUSINESS_KEY});

    private RowData row(String amount, String paid, String total, String details) throws Exception {
        String json = "{\"obsrv_meta\":{\"syncts\":123},\"items\":[{\"id\":\"key-1\"}],\"amount\":" + amount
                + ",\"paid\":" + paid + ",\"total\":" + total + ",\"details\":" + details + "}";
        RoutedRecord record = new RoutedRecord();
        record.value = json.getBytes(StandardCharsets.UTF_8);
        RoutedRowConverter converter = new RoutedRowConverter("orders", "items.0.id", TYPE, ZoneOffset.UTC);
        converter.open(new Configuration());
        return converter.toRow(record);
    }

    @Test
    public void preservesDecimalPrecisionAndFindsNestedBusinessKey() throws Exception {
        String total = "9876543210987654321.09";
        RowData row = row("10", "true", total, "{\"count\":0}");
        assertEquals(new BigDecimal(total), row.getDecimal(2, 25, 2).toBigDecimal());
        assertEquals("key-1", row.getString(4).toString());
    }

    @Test
    public void rejectsValuesThatWouldOtherwiseBeSilentlyChanged() {
        assertThrows(IllegalArgumentException.class, () -> row("12.9", "true", "1", "null"));
        assertThrows(IllegalArgumentException.class, () -> row("12", "\"pending\"", "1", "null"));
        assertThrows(IllegalArgumentException.class, () -> row("12", "true", "1.234", "null"));
        assertThrows(IllegalArgumentException.class, () -> row("12", "true", "1", "{}"));
    }
}
