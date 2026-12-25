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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Builds a single-statement upsert for HSQLDB ({@code MERGE}) and PostgreSQL ({@code ON CONFLICT}).
 * Parameters bind in this order: keys, then values.
 */
final class UpsertStatement {

    enum Dialect {
        HSQLDB, POSTGRESQL;

        static Dialect of(String jdbcUrl) {
            String url = jdbcUrl == null ? null : jdbcUrl.toLowerCase(Locale.ROOT);
            if (url != null && url.startsWith("jdbc:postgresql:")) {
                return POSTGRESQL;
            }
            if (url != null && url.startsWith("jdbc:hsqldb:")) {
                return HSQLDB;
            }
            throw new IllegalArgumentException("Unsupported JDBC URL for upserts (supported prefixes: jdbc:hsqldb:, "
                    + "jdbc:postgresql:): " + jdbcUrl);
        }
    }

    /**
     * @param sqlType the column's DDL type, used to cast parameters on HSQLDB
     */
    record Column(String name, String sqlType, boolean keepExistingWhenNull) {
        static Column of(String name, String sqlType) {
            return new Column(name, sqlType, false);
        }

        static Column keepIfNull(String name, String sqlType) {
            return new Column(name, sqlType, true);
        }
    }

    private UpsertStatement() {
    }

    static String sql(Dialect dialect, String table, List<Column> keys, List<Column> values) {
        List<Column> all = new ArrayList<>(keys);
        all.addAll(values);
        return switch (dialect) {
            case POSTGRESQL -> postgres(table, keys, values, all);
            case HSQLDB -> hsqldb(table, keys, values, all);
        };
    }

    private static String postgres(String table, List<Column> keys, List<Column> values, List<Column> all) {
        return "INSERT INTO " + table + " (" + names(all, "") + ") VALUES (" + placeholders(all.size())
                + ") ON CONFLICT (" + names(keys, "") + ") DO UPDATE SET "
                + assignments(values, "EXCLUDED.", table + ".");
    }

    private static String hsqldb(String table, List<Column> keys, List<Column> values, List<Column> all) {
        String casts = all.stream().map(c -> "CAST(? AS " + c.sqlType() + ")").collect(Collectors.joining(", "));
        String on = keys.stream().map(c -> table + "." + c.name() + " = src." + c.name())
                .collect(Collectors.joining(" AND "));
        return "MERGE INTO " + table + " USING (VALUES (" + casts + ")) AS src(" + names(all, "") + ") ON " + on
                + " WHEN MATCHED THEN UPDATE SET " + assignments(values, "src.", table + ".")
                + " WHEN NOT MATCHED THEN INSERT (" + names(all, "") + ") VALUES (" + names(all, "src.") + ")";
    }

    private static String assignments(List<Column> values, String source, String target) {
        return values.stream().map(c -> c.name() + " = " + (c.keepExistingWhenNull()
                ? "COALESCE(" + source + c.name() + ", " + target + c.name() + ")"
                : source + c.name())).collect(Collectors.joining(", "));
    }

    private static String names(List<Column> columns, String prefix) {
        return columns.stream().map(c -> prefix + c.name()).collect(Collectors.joining(", "));
    }

    private static String placeholders(int count) {
        return Stream.generate(() -> "?").limit(count).collect(Collectors.joining(", "));
    }
}
