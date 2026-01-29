package io.trino.plugin.teradata;

import com.google.inject.Inject;
import io.trino.plugin.jdbc.BaseJdbcClient;
import io.trino.plugin.jdbc.BaseJdbcConfig;
import io.trino.plugin.jdbc.ConnectionFactory;
import io.trino.plugin.jdbc.JdbcColumnHandle;
import io.trino.plugin.jdbc.JdbcSplit;
import io.trino.plugin.jdbc.JdbcTableHandle;
import io.trino.plugin.jdbc.QueryBuilder;
import io.trino.plugin.jdbc.WriteMapping;
import io.trino.plugin.jdbc.logging.RemoteQueryModifier;
import io.trino.spi.StandardErrorCode;
import io.trino.plugin.jdbc.JdbcErrorCode;
import io.trino.plugin.jdbc.RemoteTableName;
import io.trino.spi.TrinoException;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.SchemaNotFoundException;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.connector.TableNotFoundException;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeManager;

import io.trino.plugin.base.mapping.IdentifierMapping;
import io.trino.plugin.jdbc.JdbcTypeHandle;
import io.trino.plugin.jdbc.ColumnMapping;

import io.airlift.log.Logger;

import jakarta.annotation.Nullable;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Collection;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import static com.google.common.collect.Iterables.getOnlyElement;
import java.sql.Types;
import static io.trino.plugin.jdbc.StandardColumnMappings.*;
import io.trino.spi.type.DecimalType;
import static io.trino.spi.type.TimeType.TIME_MICROS;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MICROS;

public class TeradataClient
        extends BaseJdbcClient {
    private static final Logger log = Logger.get(TeradataClient.class);

    private final ConnectionFactory connectionFactory;

    @Inject
    public TeradataClient(
            BaseJdbcConfig config,
            ConnectionFactory connectionFactory,
            QueryBuilder queryBuilder,
            TypeManager typeManager,
            IdentifierMapping identifierMapping,
            RemoteQueryModifier remoteQueryModifier) {
        super("\"", connectionFactory, queryBuilder, config.getJdbcTypesMappedToVarchar(), identifierMapping,
                remoteQueryModifier, false);
        this.connectionFactory = connectionFactory;
    }

    @Override
    public Optional<String> getTableComment(ResultSet resultSet) {
        // Teradata might not return comments in standard JDBC way, leaving empty for
        // now
        return Optional.empty();
    }

    @Override
    public WriteMapping toWriteMapping(ConnectorSession session, Type type) {
        throw new TrinoException(StandardErrorCode.NOT_SUPPORTED, "Write not supported");
    }

    @Override
    public Optional<ColumnMapping> toColumnMapping(ConnectorSession session, Connection connection,
            JdbcTypeHandle typeHandle) {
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
                return Optional.of(realColumnMapping());
            case Types.DOUBLE:
                return Optional.of(doubleColumnMapping());
            case Types.NUMERIC:
            case Types.DECIMAL:
                int precision = typeHandle.requiredDecimalDigits();
                int scale = typeHandle.requiredDecimalDigits(); // Wait, precision is columnSize, scale is decimalDigits
                return Optional.of(decimalColumnMapping(DecimalType.createDecimalType(
                        typeHandle.requiredColumnSize(),
                        typeHandle.requiredDecimalDigits())));
            case Types.CHAR:
            case Types.NCHAR:
                return Optional.of(defaultCharColumnMapping(typeHandle.requiredColumnSize(), false));
            case Types.VARCHAR:
            case Types.NVARCHAR:
            case Types.LONGVARCHAR:
            case Types.LONGNVARCHAR:
                return Optional.of(defaultVarcharColumnMapping(typeHandle.requiredColumnSize(), false));
            case Types.DATE:
                return Optional.of(dateColumnMappingUsingLocalDate());
            case Types.TIME:
                return Optional.of(timeColumnMapping(TIME_MICROS));
            case Types.TIMESTAMP:
                return Optional.of(timestampColumnMapping(TIMESTAMP_MICROS));
        }
        return Optional.empty();
    }

    // Additional overrides for Teradata specific SQL syntax would go here
    // e.g. dealing with LIMIT vs TOP, or data types.

    @Override
    public Collection<String> listSchemas(Connection connection) {
        try {
            ResultSet resultSet = connection.getMetaData().getSchemas();
            ImmutableSet.Builder<String> schemaNames = ImmutableSet.builder();
            while (resultSet.next()) {
                String schemaName = resultSet.getString(1).toLowerCase();
                log.info("Schemas list: " + schemaName);
                schemaNames.add(schemaName);
            }
            return schemaNames.build();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    protected ResultSet getTables(Connection connection, String schemaName,
            String tableName) throws SQLException {
        // We filter just VIEW, TABLE and SYNONYM. For more table types:
        // connection.getMetaData().getTableTypes()
        return connection.getMetaData().getTables(null, schemaName, tableName,
                new String[] { "VIEW", "TABLE", "SYNONYM" });
    }

    @Override
    public Optional<JdbcTableHandle> getTableHandle(ConnectorSession session, SchemaTableName schemaTableName) {
        try (Connection connection = connectionFactory.openConnection(session)) {
            DatabaseMetaData metadata = connection.getMetaData();
            String jdbcSchemaName = schemaTableName.getSchemaName();
            String jdbcTableName = schemaTableName.getTableName();
            if (metadata.storesUpperCaseIdentifiers()) {
                jdbcSchemaName = jdbcSchemaName.toUpperCase();
                jdbcTableName = jdbcTableName.toUpperCase();
            }
            try (ResultSet resultSet = getTables(connection, jdbcSchemaName, jdbcTableName)) {
                List<JdbcTableHandle> tableHandles = new ArrayList<>();
                while (resultSet.next()) {
                    tableHandles.add(
                            new JdbcTableHandle(
                                    schemaTableName,
                                    new RemoteTableName(
                                            Optional.ofNullable(resultSet.getString("TABLE_CAT")),
                                            Optional.ofNullable(resultSet.getString("TABLE_SCHEM")),
                                            resultSet.getString("TABLE_NAME")),
                                    Optional.empty()));
                }
                if (tableHandles.isEmpty()) {
                    return Optional.empty();
                }
                if (tableHandles.size() > 1) {
                    throw new TrinoException(StandardErrorCode.NOT_SUPPORTED,
                            "Multiple tables matched: " + schemaTableName);
                }
                return Optional.of(getOnlyElement(tableHandles));
            }
        } catch (SQLException e) {
            throw new TrinoException(JdbcErrorCode.JDBC_ERROR, e);
        }
    }

    @Override
    public List<JdbcColumnHandle> getColumns(ConnectorSession session, SchemaTableName schemaTableName,
            RemoteTableName remoteTableName) {
        try (Connection connection = connectionFactory.openConnection(session)) {
            // we are not able to manage synonims from Teradata
            DatabaseMetaData metadata = connection.getMetaData();

            String jdbcSchemaName = remoteTableName.getSchemaName().orElse(null);
            String jdbcTableName = remoteTableName.getTableName();

            try (ResultSet resultSet = metadata.getColumns(null, jdbcSchemaName, jdbcTableName, null)) {
                List<JdbcColumnHandle> columns = new ArrayList<>();
                boolean found = false;
                while (resultSet.next()) {
                    found = true;
                    JdbcTypeHandle typeHandle = new JdbcTypeHandle(
                            resultSet.getInt("DATA_TYPE"),
                            Optional.ofNullable(resultSet.getString("TYPE_NAME")),
                            Optional.of(resultSet.getInt("COLUMN_SIZE")),
                            Optional.of(resultSet.getInt("DECIMAL_DIGITS")),
                            Optional.empty(),
                            Optional.empty());
                    Type columnType = toColumnMapping(session, connection, typeHandle)
                            .map(ColumnMapping::getType)
                            .orElse(null);
                    // skip unsupported column types
                    if (columnType != null) {
                        String columnName = resultSet.getString("COLUMN_NAME");
                        columns.add(new JdbcColumnHandle(columnName, typeHandle, columnType));
                    }
                }
                if (!found) {
                    throw new TableNotFoundException(schemaTableName);
                }
                if (columns.isEmpty()) {
                    throw new TrinoException(StandardErrorCode.NOT_SUPPORTED,
                            String.format("Table has no supported column types: %s", schemaTableName));
                }
                return ImmutableList.copyOf(columns);
            }
        } catch (SQLException e) {
            throw new TrinoException(JdbcErrorCode.JDBC_ERROR, e);
        }
    }

    public List<SchemaTableName> getTableNames(ConnectorSession session, Optional<String> schema) {
        try (Connection connection = connectionFactory.openConnection(session)) {
            DatabaseMetaData metadata = connection.getMetaData();
            String schemaName = schema.orElse(null);
            if (metadata.storesUpperCaseIdentifiers() && (schemaName != null)) {
                schemaName = schemaName.toUpperCase();
            }
            try (ResultSet resultSet = getTables(connection, schemaName, null)) {
                ImmutableList.Builder<SchemaTableName> list = ImmutableList.builder();
                while (resultSet.next()) {
                    list.add(getSchemaTableName(resultSet));
                }
                return list.build();
            }
        } catch (SQLException e) {
            throw new TrinoException(JdbcErrorCode.JDBC_ERROR, e);
        }
    }

    protected SchemaTableName getSchemaTableName(ResultSet resultSet)
            throws SQLException {
        String tableSchema = resultSet.getString("TABLE_SCHEM");
        String tableName = resultSet.getString("TABLE_NAME");
        if (tableSchema != null) {
            tableSchema = tableSchema.toLowerCase();
        }
        if (tableName != null) {
            tableName = tableName.toLowerCase();
        }
        return new SchemaTableName(tableSchema, tableName);
    }

    @Override
    public PreparedStatement buildSql(ConnectorSession session, Connection connection, JdbcSplit split,
            JdbcTableHandle table, List<JdbcColumnHandle> columnHandles)
            throws SQLException {
        log.info("We are debugging how sql is built!");// TODO delete
        log.info(String.format("[split]: %s", split));
        return super.buildSql(session, connection, split, table, columnHandles);
    }

    @Override
    protected void execute(ConnectorSession session, Connection connection, String query) throws SQLException {
        // TODO analyze sql query and eventually translate into Teradata dialect
        log.info(String.format("We just received the following query for execution: %s", query));
        super.execute(session, connection, rewriteQuery(query));
    }

    @VisibleForTesting
    protected String rewriteQuery(String query) {
        return query;
    }
}
