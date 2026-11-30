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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Borrows every connection of a {@link JdbcDistributionStore}'s pool, so the next store call has to wait for one.
 * Closing the hold returns the connections. Lets tests outside this package exhaust a real pool.
 */
public final class ConnectionHold implements AutoCloseable {

    private final List<Connection> connections = new ArrayList<>();

    private ConnectionHold(JdbcDistributionStore store) throws SQLException {
        var dataSource = store.dataSource();
        try {
            for (int i = 0; i < dataSource.getMaxTotal(); i++) {
                connections.add(dataSource.getConnection());
            }
        } catch (SQLException | RuntimeException e) {
            close();
            throw e;
        }
    }

    /** Takes every connection of {@code store}'s pool. */
    public static ConnectionHold all(DistributionStore store) throws SQLException {
        return new ConnectionHold((JdbcDistributionStore) store);
    }

    @Override
    public void close() {
        for (Connection connection : connections) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // Returning a connection to the pool does not fail for HSQLDB.
            }
        }
        connections.clear();
    }
}
