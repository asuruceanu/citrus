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

import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcAccountStorePostgresIT extends AccountStoreContract {
    private String database;

    @BeforeAll
    static void startPostgres() {
        assumeTrue(PostgresTestDatabase.start(), "PostgreSQL fixture requires Docker");
    }

    @BeforeEach
    void createDatabase() {
        database = PostgresTestDatabase.newDatabaseUrl();
    }

    @Override
    String url() {
        return database;
    }

    @Override
    String username() {
        return PostgresTestDatabase.username();
    }

    @Override
    String password() {
        return PostgresTestDatabase.password();
    }
}
