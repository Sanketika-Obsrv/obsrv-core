package org.sunbird.obsrv.iceberg;

import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.table.types.logical.ArrayType;
import org.apache.flink.table.types.logical.BinaryType;
import org.apache.flink.table.types.logical.DecimalType;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.table.types.logical.MapType;
import org.apache.flink.table.types.logical.RowType;

import java.math.BigDecimal;
import java.util.Base64;

/** Flink's JSON converter coerces booleans and truncates fractional integers. Reject such inputs before conversion. */
final class JsonFieldValidation {
    static void validate(JsonNode value, LogicalType type, String path) {
        if (value.isMissingNode() || value.isNull()) {
            require(type.isNullable(), path, type);
            return;
        }
        switch (type.getTypeRoot()) {
            case ROW:
                require(value.isObject(), path, type);
                for (RowType.RowField field : ((RowType) type).getFields()) {
                    validate(value.path(field.getName()), field.getType(), path + "." + field.getName());
                }
                break;
            case ARRAY:
                require(value.isArray(), path, type);
                for (JsonNode item : value) {
                    validate(item, ((ArrayType) type).getElementType(), path + "[]");
                }
                break;
            case MAP:
                require(value.isObject(), path, type);
                value.elements().forEachRemaining(item -> validate(item, ((MapType) type).getValueType(), path + "{}"));
                break;
            case BOOLEAN:
                require(value.isBoolean(), path, type);
                break;
            case INTEGER:
                require(value.isIntegralNumber() && value.canConvertToInt(), path, type);
                break;
            case BIGINT:
                require(value.isIntegralNumber() && value.canConvertToLong(), path, type);
                break;
            case FLOAT:
                require(value.isNumber() && Float.isFinite(value.floatValue()), path, type);
                break;
            case DOUBLE:
                require(value.isNumber() && Double.isFinite(value.doubleValue()), path, type);
                break;
            case BINARY:
                require(value.isTextual() && Base64.getDecoder().decode(value.textValue()).length == ((BinaryType) type).getLength(), path, type);
                break;
            case DECIMAL:
                require(value.isNumber(), path, type);
                DecimalType decimal = (DecimalType) type;
                BigDecimal number = value.decimalValue().stripTrailingZeros();
                require(number.signum() == 0 || (number.scale() <= decimal.getScale()
                        && (long) number.precision() - number.scale() <= decimal.getPrecision() - decimal.getScale()), path, type);
                break;
            default:
                // Strings, ISO date/time and base64 binary use the Flink JSON format.
                require(value.isTextual(), path, type);
        }
    }

    private static void require(boolean valid, String path, LogicalType type) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid or missing " + path + " (expected " + type.asSummaryString() + ")");
        }
    }
}
