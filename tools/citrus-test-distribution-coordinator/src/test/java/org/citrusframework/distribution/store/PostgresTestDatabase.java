/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.citrusframework.distribution.store;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One PostgreSQL container shared by all coordinator tests of the JVM. It stops through a shutdown hook (and
 * Testcontainers' Ryuk), so a test class that finishes first does not stop it under another one.
 */
public final class PostgresTestDatabase {

    private static final AtomicInteger DATABASES = new AtomicInteger();

    private static PostgreSQLContainer postgres;

    private PostgresTestDatabase() {
    }

    /** Starts the shared container once per JVM; returns false (and starts nothing) without Docker. */
    public static synchronized boolean start() {
        if (postgres != null) {
            return true;
        }
        if (!isDockerAvailable()) {
            return false;
        }
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:16-alpine");
        container.start();
        Runtime.getRuntime().addShutdownHook(new Thread(container::stop));
        postgres = container;
        return true;
    }

    /** Creates an empty database and returns its JDBC URL. Requires {@link #start()} to have returned true. */
    public static String newDatabaseUrl() {
        PostgreSQLContainer container = requireStarted();
        String name = "dist_" + DATABASES.incrementAndGet();
        try (Connection conn = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(), container.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE " + name);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create database " + name, e);
        }
        return "jdbc:postgresql://" + container.getHost() + ":" + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
                + "/" + name;
    }

    public static String username() {
        return requireStarted().getUsername();
    }

    public static String password() {
        return requireStarted().getPassword();
    }

    private static synchronized PostgreSQLContainer requireStarted() {
        if (postgres == null) {
            throw new IllegalStateException("PostgresTestDatabase.start() has not returned true");
        }
        return postgres;
    }

    private static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
