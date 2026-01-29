package io.trino.plugin.teradata;

import com.google.inject.Binder;
import com.google.inject.Module;
import com.google.inject.Provides;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import io.trino.plugin.jdbc.BaseJdbcConfig;
import io.trino.plugin.jdbc.ConnectionFactory;
import io.trino.plugin.jdbc.DriverConnectionFactory;
import io.trino.plugin.jdbc.ForBaseJdbc;
import io.trino.plugin.jdbc.JdbcClient;
import io.opentelemetry.api.OpenTelemetry;
import io.trino.plugin.jdbc.credential.CredentialProvider;
import io.trino.plugin.jdbc.credential.DefaultCredentialPropertiesProvider;
import io.trino.plugin.jdbc.credential.StaticCredentialProvider;
import com.teradata.jdbc.TeraDriver;

import java.util.Optional;
import java.util.Properties;

import static io.airlift.configuration.ConfigBinder.configBinder;

public class TeradataClientModule implements Module {
    @Override
    public void configure(Binder binder) {
        // 1. Bind configuration
        configBinder(binder).bindConfig(TeradataConfig.class);

        // 2. Bind JdbcClient with ForBaseJdbc annotation manually
        // Trino 479: JdbcModule.newBinder removed, using manual binding
        binder.bind(JdbcClient.class).annotatedWith(ForBaseJdbc.class).to(TeradataClient.class).in(Scopes.SINGLETON);
    }

    // 3. Create ConnectionFactory
    @Provides
    @Singleton
    @ForBaseJdbc
    public static ConnectionFactory createConnectionFactory(BaseJdbcConfig config, TeradataConfig teradataConfig,
            OpenTelemetry openTelemetry) {
        Properties properties = new Properties(); // Create empty properties or add defaults if needed

        CredentialProvider credentialProvider = new StaticCredentialProvider(
                Optional.ofNullable(teradataConfig.getUser()),
                Optional.ofNullable(teradataConfig.getPassword()));

        return new DriverConnectionFactory(
                new TeraDriver(),
                config.getConnectionUrl(),
                properties,
                new DefaultCredentialPropertiesProvider(credentialProvider),
                openTelemetry);
    }
}