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
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Predicate;

import org.citrusframework.distribution.cache.BlobCacheDirectory;

import static org.citrusframework.distribution.store.JdbcAccountStore.update;
import static org.citrusframework.distribution.store.JdbcBrowserSessionStore.value;

public final class JdbcStagingStore {
    private final JdbcDistributionStore database;
    private final JdbcCredentialStore credentials;

    public JdbcStagingStore(JdbcDistributionStore database, JdbcCredentialStore credentials) {
        this.database = database;
        this.credentials = credentials;
    }

    public void recordOutput(String run, String digest) {
        database.transact("record verified run output", conn -> {
            value(conn, "SELECT session_id FROM dist_sessions WHERE session_id=? FOR UPDATE", run);
            if (value(conn, "SELECT digest FROM dist_run_outputs WHERE session_id=? AND digest=?", run, digest) == null) {
                update(conn, "INSERT INTO dist_run_outputs VALUES (?,?)", run, digest);
            }
            return null;
        });
    }

    public boolean hasOutput(String run, String digest) {
        return database.transact("check verified run output", conn ->
                value(conn, "SELECT digest FROM dist_run_outputs WHERE session_id=? AND digest=?", run, digest) != null);
    }

    public boolean owns(String owner, String run) {
        return database.transact("check run ownership", conn -> owner.equals(value(conn,
                "SELECT client_id FROM dist_run_owners WHERE session_id=?", run)));
    }

    private String authorize(Connection conn, String bearerDigest, String run) throws SQLException {
        String owner = value(conn, "SELECT client_id FROM dist_run_owners WHERE session_id=?", run);
        if (owner == null) throw new JdbcBrowserSessionStore.Forbidden();
        // Serialize verified-digest changes across concurrent runs and credential revocation.
        value(conn, "SELECT client_id FROM dist_api_credentials WHERE client_id=? FOR UPDATE", owner);
        var identity = credentials.resolve(conn, bearerDigest);
        if (!owner.equals(identity.clientId()) || !"ACCOUNT".equals(identity.kind()) || !identity.permissions().contains("runs.submit")) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        if (!"RUNNING".equals(value(conn, "SELECT status FROM dist_sessions WHERE session_id=? FOR UPDATE", run))) {
            throw new JdbcAccountStore.Conflict("Run is closed");
        }
        return owner;
    }

    public List<String> declare(String bearer, String run, Collection<String> digests, Predicate<String> cached) {
        return database.transact("declare run inputs", conn -> {
            String owner = authorize(conn, bearer, run);
            var missing = new ArrayList<String>();
            for (String digest : new LinkedHashSet<>(digests)) {
                BlobCacheDirectory.validateDigest(digest);
                boolean ready = value(conn, "SELECT digest FROM dist_verified_inputs WHERE client_id=? AND digest=?", owner, digest) != null
                        && cached.test(digest);
                if (update(conn, "UPDATE dist_staged_inputs SET ready=? WHERE session_id=? AND digest=?", ready, run, digest) == 0) {
                    update(conn, "INSERT INTO dist_staged_inputs VALUES (?,?,?)", run, digest, ready);
                }
                if (!ready) missing.add(digest);
            }
            return missing;
        });
    }

    public void upload(String bearer, String run, String digest, boolean verified) {
        BlobCacheDirectory.validateDigest(digest);
        database.transact("authorize run input", conn -> {
            String owner = authorize(conn, bearer, run);
            if (value(conn, "SELECT digest FROM dist_staged_inputs WHERE session_id=? AND digest=?", run, digest) == null) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            if (verified) {
                update(conn, "UPDATE dist_staged_inputs SET ready=TRUE WHERE session_id=? AND digest=?", run, digest);
                if (value(conn, "SELECT digest FROM dist_verified_inputs WHERE client_id=? AND digest=?", owner, digest) == null) {
                    update(conn, "INSERT INTO dist_verified_inputs VALUES (?,?)", owner, digest);
                }
            }
            return null;
        });
    }

    public void requireReady(String bearer, String run, Collection<String> digests, Predicate<String> cached) {
        database.transact("verify run manifest", conn -> {
            authorize(conn, bearer, run);
            for (String digest : new LinkedHashSet<>(digests)) {
                BlobCacheDirectory.validateDigest(digest);
                if (value(conn, "SELECT digest FROM dist_staged_inputs WHERE session_id=? AND digest=? AND ready", run, digest) == null
                        || !cached.test(digest)) {
                    throw new JdbcAccountStore.Conflict("Run input requires staging");
                }
            }
            return null;
        });
    }
}
