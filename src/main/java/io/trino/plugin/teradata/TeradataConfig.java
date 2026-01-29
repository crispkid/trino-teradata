package io.trino.plugin.teradata;

import io.airlift.configuration.Config;
import io.airlift.configuration.ConfigDescription;

public class TeradataConfig {
    // Add custom configuration properties here if needed
    private String connectionUrl;
    private String user;
    private String password;

    public String getConnectionUrl() {
        return connectionUrl;
    }

    // 必須有這個註解，且對應 properties 檔案中的鍵值
    @Config("connection-url")
    @ConfigDescription("Teradata JDBC connection URL")
    public TeradataConfig setConnectionUrl(String connectionUrl) {
        this.connectionUrl = connectionUrl;
        return this;
    }

    public String getUser() {
        return user;
    }

    @Config("connection-user")
    public TeradataConfig setUser(String user) {
        this.user = user;
        return this;
    }

    public String getPassword() {
        return password;
    }

    @Config("connection-password")
    public TeradataConfig setPassword(String password) {
        this.password = password;
        return this;
    }
}
