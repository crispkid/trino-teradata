package io.trino.plugin.teradata;

import com.google.common.collect.ImmutableSet;
import io.trino.plugin.base.mapping.DefaultIdentifierMapping;
import io.trino.plugin.jdbc.BaseJdbcConfig;
import io.trino.plugin.jdbc.ColumnMapping;
import io.trino.plugin.jdbc.DefaultQueryBuilder;
import io.trino.plugin.jdbc.JdbcTypeHandle;
import io.trino.plugin.jdbc.UnsupportedTypeHandling;
import io.trino.plugin.jdbc.logging.RemoteQueryModifier;
import io.trino.spi.TrinoException;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.type.Type;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.trino.plugin.jdbc.UnsupportedTypeHandling.CONVERT_TO_VARCHAR;
import static io.trino.plugin.jdbc.UnsupportedTypeHandling.IGNORE;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.CharType.createCharType;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DecimalType.createDecimalType;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimeType.TIME_MICROS;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MICROS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.VarbinaryType.VARBINARY;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static io.trino.spi.type.VarcharType.createVarcharType;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestTeradataClient {
    private static final TeradataClient CLIENT = createClient(new BaseJdbcConfig());

    @Test
    public void testSupportedTypeMappings() {
        assertMapping(Types.BOOLEAN, BOOLEAN);
        assertMapping(Types.BIT, BOOLEAN);
        assertMapping(Types.TINYINT, TINYINT);
        assertMapping(Types.SMALLINT, SMALLINT);
        assertMapping(Types.INTEGER, INTEGER);
        assertMapping(Types.BIGINT, BIGINT);
        assertMapping(Types.DATE, DATE);
        assertMapping(Types.TIME, TIME_MICROS);
        assertMapping(Types.TIMESTAMP, TIMESTAMP_MICROS);
        assertMapping(Types.BINARY, VARBINARY);
        assertMapping(Types.VARBINARY, VARBINARY);
        assertMapping(Types.LONGVARBINARY, VARBINARY);

        assertThat(mappedType(typeHandle(Types.CHAR, 10, 0), IGNORE)).contains(createCharType(10));
        assertThat(mappedType(typeHandle(Types.VARCHAR, 50, 0), IGNORE)).contains(createVarcharType(50));
    }

    @Test
    public void testFloatingPointTypesMapToDouble() {
        // Teradata REAL, FLOAT and DOUBLE PRECISION are the same 8-byte type
        assertMapping(Types.REAL, DOUBLE);
        assertMapping(Types.FLOAT, DOUBLE);
        assertMapping(Types.DOUBLE, DOUBLE);
    }

    @Test
    public void testDecimalMapping() {
        assertThat(mappedType(typeHandle(Types.DECIMAL, 18, 4), IGNORE)).contains(createDecimalType(18, 4));
        assertThat(mappedType(typeHandle(Types.NUMERIC, 38, 0), IGNORE)).contains(createDecimalType(38, 0));
    }

    @Test
    public void testDecimalOutsideTrinoRangeIsUnsupported() {
        // must not throw: a single such column used to make the whole table unreadable
        assertThat(mappedType(typeHandle(Types.DECIMAL, 40, 2), IGNORE)).isEmpty();
        assertThat(mappedType(typeHandle(Types.DECIMAL, 0, 0), IGNORE)).isEmpty();
        assertThat(mappedType(typeHandle(Types.DECIMAL, 40, 2), CONVERT_TO_VARCHAR)).contains(VARCHAR);
    }

    @Test
    public void testUnsupportedTypeHandling() {
        assertThat(mappedType(typeHandle(Types.BLOB, 100, 0), IGNORE)).isEmpty();
        assertThat(mappedType(typeHandle(Types.BLOB, 100, 0), CONVERT_TO_VARCHAR)).contains(VARCHAR);
    }

    @Test
    public void testJdbcTypesMappedToVarchar() {
        TeradataClient client = createClient(new BaseJdbcConfig().setJdbcTypesMappedToVarchar(ImmutableSet.of("JSON")));
        JdbcTypeHandle json = new JdbcTypeHandle(
                Types.OTHER, Optional.of("JSON"), Optional.of(100), Optional.empty(), Optional.empty(), Optional.empty());

        assertThat(client.toColumnMapping(session(IGNORE), null, json).map(ColumnMapping::getType)).contains(VARCHAR);
        assertThat(CLIENT.toColumnMapping(session(IGNORE), null, json)).isEmpty();
    }

    @Test
    public void testWritesAreRejected() {
        assertThatThrownBy(() -> CLIENT.toWriteMapping(session(IGNORE), BIGINT))
                .isInstanceOf(TrinoException.class)
                .hasMessageContaining("read-only");
    }

    @Test
    public void testGetTablesEscapesWildcards()
            throws Exception {
        List<Object[]> calls = new ArrayList<>();
        DatabaseMetaData metadata = proxy(DatabaseMetaData.class, (method, args) -> switch (method) {
            case "getSearchStringEscape" -> "\\";
            case "getTables" -> {
                calls.add(args);
                yield resultSet(List.of(), new AtomicBoolean());
            }
            default -> throw new UnsupportedOperationException(method);
        });
        Connection connection = proxy(Connection.class, (method, args) -> switch (method) {
            case "getMetaData" -> metadata;
            default -> throw new UnsupportedOperationException(method);
        });

        CLIENT.getTables(connection, Optional.of("my_db"), Optional.of("sales_2024%"));

        assertThat(calls).hasSize(1);
        Object[] args = calls.get(0);
        assertThat(args[0]).isNull();
        // "_" and "%" are escaped, so "sales_2024" can no longer match "salesX2024"
        assertThat(args[1]).isEqualTo("my\\_db");
        assertThat(args[2]).isEqualTo("sales\\_2024\\%");
        assertThat((String[]) args[3]).containsExactly("TABLE", "VIEW", "SYNONYM");
    }

    @Test
    public void testListSchemas() {
        AtomicBoolean closed = new AtomicBoolean();
        DatabaseMetaData metadata = proxy(DatabaseMetaData.class, (method, args) -> switch (method) {
            case "getSchemas" -> resultSet(List.of("Sales", "information_schema", "DBC"), closed);
            default -> throw new UnsupportedOperationException(method);
        });
        Connection connection = proxy(Connection.class, (method, args) -> switch (method) {
            case "getMetaData" -> metadata;
            default -> throw new UnsupportedOperationException(method);
        });

        // names are returned as stored; lower-casing is done by Trino's identifier mapping
        assertThat(CLIENT.listSchemas(connection)).containsExactlyInAnyOrder("Sales", "DBC");
        assertThat(closed).isTrue();
    }

    private static void assertMapping(int jdbcType, Type expected) {
        assertThat(mappedType(typeHandle(jdbcType, 0, 0), IGNORE)).contains(expected);
    }

    private static Optional<Type> mappedType(JdbcTypeHandle typeHandle, UnsupportedTypeHandling unsupportedTypeHandling) {
        return CLIENT.toColumnMapping(session(unsupportedTypeHandling), null, typeHandle).map(ColumnMapping::getType);
    }

    private static JdbcTypeHandle typeHandle(int jdbcType, int columnSize, int decimalDigits) {
        return new JdbcTypeHandle(
                jdbcType,
                Optional.of("TEST_TYPE"),
                Optional.of(columnSize),
                Optional.of(decimalDigits),
                Optional.empty(),
                Optional.empty());
    }

    private static TeradataClient createClient(BaseJdbcConfig config) {
        return new TeradataClient(
                config,
                session -> {
                    throw new UnsupportedOperationException("no connection in unit tests");
                },
                new DefaultQueryBuilder(RemoteQueryModifier.NONE),
                new DefaultIdentifierMapping(),
                RemoteQueryModifier.NONE);
    }

    private static ConnectorSession session(UnsupportedTypeHandling unsupportedTypeHandling) {
        return proxy(ConnectorSession.class, (method, args) -> switch (method) {
            case "getProperty" -> {
                assertThat(args[0]).isEqualTo("unsupported_type_handling");
                yield unsupportedTypeHandling;
            }
            default -> throw new UnsupportedOperationException(method);
        });
    }

    private static ResultSet resultSet(List<String> firstColumnValues, AtomicBoolean closed) {
        Iterator<String> rows = firstColumnValues.iterator();
        String[] current = new String[1];
        return proxy(ResultSet.class, (method, args) -> switch (method) {
            case "next" -> {
                if (!rows.hasNext()) {
                    yield false;
                }
                current[0] = rows.next();
                yield true;
            }
            case "getString" -> current[0];
            case "close" -> {
                closed.set(true);
                yield null;
            }
            default -> throw new UnsupportedOperationException(method);
        });
    }

    private interface Handler {
        Object handle(String method, Object[] args)
                throws Exception;
    }

    private static <T> T proxy(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(
                TestTeradataClient.class.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> handler.handle(method.getName(), args)));
    }
}
