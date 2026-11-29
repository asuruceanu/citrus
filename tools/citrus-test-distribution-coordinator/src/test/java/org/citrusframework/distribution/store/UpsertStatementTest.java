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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.citrusframework.distribution.store.UpsertStatement.Column;
import org.citrusframework.distribution.store.UpsertStatement.Dialect;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UpsertStatementTest {

    private static final List<Column> KEYS = List.of(Column.of("id", "VARCHAR(64)"));

    private static List<Column> values(boolean keepN) {
        return List.of(Column.of("host", "VARCHAR(255)"),
                keepN ? Column.keepIfNull("n", "INT") : Column.of("n", "INT"));
    }

    private static Connection open() throws SQLException {
        Connection conn = DriverManager.getConnection("jdbc:hsqldb:mem:upsert" + UUID.randomUUID(), "SA", "");
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE t (id VARCHAR(64) PRIMARY KEY, host VARCHAR(255), n INT)");
        }
        return conn;
    }

    private static void upsert(Connection conn, boolean keepN, String id, String host, Integer n) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(UpsertStatement.sql(Dialect.HSQLDB, "t", KEYS, values(keepN)))) {
            ps.setString(1, id);
            ps.setString(2, host);
            ps.setObject(3, n);
            ps.executeUpdate();
        }
    }

    private static void assertRow(Connection conn, String host, Integer n) throws SQLException {
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("SELECT id, host, n FROM t")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("host")).isEqualTo(host);
            assertThat((Integer) rs.getObject("n")).isEqualTo(n);
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void insertsThenUpdatesInOneStatement() throws SQLException {
        try (Connection conn = open()) {
            upsert(conn, false, "a", "h1", 1);
            upsert(conn, false, "a", "h2", 2);
            assertRow(conn, "h2", 2);
        }
    }

    @Test
    void keepIfNullColumnKeepsStoredValue() throws SQLException {
        try (Connection conn = open()) {
            upsert(conn, true, "a", "h1", 1);
            upsert(conn, true, "a", "h2", null);
            assertRow(conn, "h2", 1);
        }
    }

    @Test
    void plainColumnIsOverwrittenWithNull() throws SQLException {
        try (Connection conn = open()) {
            upsert(conn, false, "a", "h1", 1);
            upsert(conn, false, "a", null, 1);
            assertRow(conn, null, 1);
        }
    }

    @Test
    void postgresSqlUsesOnConflict() {
        assertThat(UpsertStatement.sql(Dialect.POSTGRESQL, "t", KEYS, values(true))).isEqualTo(
                "INSERT INTO t (id, host, n) VALUES (?, ?, ?) ON CONFLICT (id) DO UPDATE SET "
                        + "host = EXCLUDED.host, n = COALESCE(EXCLUDED.n, t.n)");
    }

    @Test
    void dialectFromUrl() {
        assertThat(Dialect.of("jdbc:postgresql://x/y")).isEqualTo(Dialect.POSTGRESQL);
        assertThat(Dialect.of("jdbc:hsqldb:mem:a")).isEqualTo(Dialect.HSQLDB);
        assertThat(Dialect.of("jdbc:hsqldb:file:/a")).isEqualTo(Dialect.HSQLDB);
        assertThat(Dialect.of("JDBC:PostgreSQL://x/y")).isEqualTo(Dialect.POSTGRESQL);
        assertThat(Dialect.of("jdbc:HSQLDB:mem:a")).isEqualTo(Dialect.HSQLDB);
        assertThatThrownBy(() -> Dialect.of("jdbc:mysql://x")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("jdbc:hsqldb:").hasMessageContaining("jdbc:postgresql:");
    }
}
