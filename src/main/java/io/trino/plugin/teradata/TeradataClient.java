package io.trino.plugin.teradata;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import io.trino.plugin.base.mapping.IdentifierMapping;
import io.trino.plugin.jdbc.BaseJdbcClient;
import io.trino.plugin.jdbc.BaseJdbcConfig;
import io.trino.plugin.jdbc.ColumnMapping;
import io.trino.plugin.jdbc.ConnectionFactory;
import io.trino.plugin.jdbc.JdbcTypeHandle;
import io.trino.plugin.jdbc.QueryBuilder;
import io.trino.plugin.jdbc.WriteMapping;
import io.trino.plugin.jdbc.logging.RemoteQueryModifier;
import io.trino.spi.TrinoException;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.type.DecimalType;
import io.trino.spi.type.Type;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static io.trino.plugin.jdbc.JdbcErrorCode.JDBC_ERROR;
import static io.trino.plugin.jdbc.StandardColumnMappings.bigintColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.booleanColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.dateColumnMappingUsingLocalDate;
import static io.trino.plugin.jdbc.StandardColumnMappings.decimalColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.defaultCharColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.defaultVarcharColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.doubleColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.integerColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.smallintColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.timeColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.timestampColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.tinyintColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.varbinaryColumnMapping;
import static io.trino.plugin.jdbc.TypeHandlingJdbcSessionProperties.getUnsupportedTypeHandling;
import static io.trino.plugin.jdbc.UnsupportedTypeHandling.CONVERT_TO_VARCHAR;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.spi.type.DecimalType.createDecimalType;
import static io.trino.spi.type.Decimals.MAX_PRECISION;
import static io.trino.spi.type.TimeType.TIME_MICROS;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MICROS;

/**
 * Read-only Teradata client. Table and column discovery is inherited from
 * {@link BaseJdbcClient}, which also escapes LIKE wildcards ({@code _} and {@code %})
 * in schema and table names before they reach the JDBC metadata calls.
 */
public class TeradataClient
        extends BaseJdbcClient {
    // Same table types as before the switch to the base implementation.
    private static final List<String> TABLE_TYPES = ImmutableList.of("TABLE", "VIEW", "SYNONYM");

    @Inject
    public TeradataClient(
            BaseJdbcConfig config,
            ConnectionFactory connectionFactory,
            QueryBuilder queryBuilder,
            IdentifierMapping identifierMapping,
            RemoteQueryModifier remoteQueryModifier) {
        super("\"", connectionFactory, queryBuilder, config.getJdbcTypesMappedToVarchar(), identifierMapping,
                remoteQueryModifier, false);
    }

    @Override
    public Collection<String> listSchemas(Connection connection) {
        // Teradata has no catalogs, so the no-argument metadata call is used instead of
        // the base implementation's getSchemas(connection.getCatalog(), null).
        try (ResultSet resultSet = connection.getMetaData().getSchemas()) {
            ImmutableSet.Builder<String> schemaNames = ImmutableSet.builder();
            while (resultSet.next()) {
                String schemaName = resultSet.getString(1); // TABLE_SCHEM
                if (schemaName != null && filterSchema(schemaName)) {
                    schemaNames.add(schemaName);
                }
            }
            return schemaNames.build();
        } catch (SQLException e) {
            throw new TrinoException(JDBC_ERROR, e);
        }
    }

    @Override
    public ResultSet getTables(Connection connection, Optional<String> remoteSchemaName,
            Optional<String> remoteTableName)
            throws SQLException {
        // Teradata has no catalogs: pass null where the base implementation passes
        // connection.getCatalog(). Names are escaped so that "_" matches literally.
        DatabaseMetaData metadata = connection.getMetaData();
        String escape = metadata.getSearchStringEscape();
        return metadata.getTables(
                null,
                escapeObjectNameForMetadataQuery(remoteSchemaName, escape).orElse(null),
                escapeObjectNameForMetadataQuery(remoteTableName, escape).orElse(null),
                TABLE_TYPES.toArray(String[]::new));
    }

    @Override
    protected Optional<List<String>> getTableTypes() {
        return Optional.of(TABLE_TYPES);
    }

    @Override
    public Optional<ColumnMapping> toColumnMapping(ConnectorSession session, Connection connection,
            JdbcTypeHandle typeHandle) {
        // Honors the jdbc-types-mapped-to-varchar catalog property
        Optional<ColumnMapping> forcedMapping = getForcedMappingToVarchar(typeHandle);
        if (forcedMapping.isPresent()) {
            return forcedMapping;
        }

        switch (typeHandle.jdbcType()) {
            case Types.BOOLEAN:
            case Types.BIT:
                return Optional.of(booleanColumnMapping());
            case Types.TINYINT:
                return Optional.of(tinyintColumnMapping());
            case Types.SMALLINT:
                return Optional.of(smallintColumnMapping());
            case Types.INTEGER:
                return Optional.of(integerColumnMapping());
            case Types.BIGINT:
                return Optional.of(bigintColumnMapping());
            case Types.REAL:
            case Types.FLOAT:
            case Types.DOUBLE:
                // In Teradata REAL, FLOAT and DOUBLE PRECISION are all the same 8-byte type
                return Optional.of(doubleColumnMapping());
            case Types.NUMERIC:
            case Types.DECIMAL: {
                Optional<DecimalType> decimalType = toDecimalType(typeHandle);
                if (decimalType.isPresent()) {
                    return Optional.of(decimalColumnMapping(decimalType.get()));
                }
                // precision Trino cannot represent: handled as an unsupported type below
                break;
            }
            case Types.CHAR:
            case Types.NCHAR:
                return Optional.of(defaultCharColumnMapping(typeHandle.requiredColumnSize(), false));
            case Types.VARCHAR:
            case Types.NVARCHAR:
            case Types.LONGVARCHAR:
            case Types.LONGNVARCHAR:
                return Optional.of(defaultVarcharColumnMapping(typeHandle.requiredColumnSize(), false));
            case Types.BINARY:
            case Types.VARBINARY:
            case Types.LONGVARBINARY:
                return Optional.of(varbinaryColumnMapping());
            case Types.DATE:
                return Optional.of(dateColumnMappingUsingLocalDate());
            case Types.TIME:
                return Optional.of(timeColumnMapping(TIME_MICROS));
            case Types.TIMESTAMP:
                return Optional.of(timestampColumnMapping(TIMESTAMP_MICROS));
            default:
                break;
        }

        // Honors unsupported-type-handling=CONVERT_TO_VARCHAR; the default (IGNORE) hides the column
        if (getUnsupportedTypeHandling(session) == CONVERT_TO_VARCHAR) {
            return mapToUnboundedVarchar(typeHandle);
        }
        return Optional.empty();
    }

    private static Optional<DecimalType> toDecimalType(JdbcTypeHandle typeHandle) {
        int precision = typeHandle.columnSize().orElse(0);
        int scale = typeHandle.decimalDigits().orElse(0);
        if (precision < 1 || precision > MAX_PRECISION || scale < 0 || scale > precision) {
            return Optional.empty();
        }
        return Optional.of(createDecimalType(precision, scale));
    }

    @Override
    public WriteMapping toWriteMapping(ConnectorSession session, Type type) {
        throw new TrinoException(NOT_SUPPORTED, "This connector is read-only: writing to Teradata is not supported");
    }
}
