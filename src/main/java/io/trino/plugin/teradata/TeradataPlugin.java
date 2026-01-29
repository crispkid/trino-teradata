package io.trino.plugin.teradata;

import io.trino.plugin.jdbc.JdbcPlugin;

public class TeradataPlugin
        extends JdbcPlugin {
    public TeradataPlugin() {
        super("teradata", TeradataClientModule::new);
    }
}
