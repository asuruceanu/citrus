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

package org.citrusframework.distribution.coordinator;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

import org.citrusframework.distribution.auth.GitHubLoginService;

/** Test-classpath entry point. Commands and acknowledgements use only the child process's private pipes. */
public final class BrowserTestLauncher {
    private BrowserTestLauncher() { }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        var now = new AtomicLong(Long.parseLong(args[1]));
        var provider = args.length > 2 ? new GitHubLoginService.Endpoints(args[2],args[2]) : GitHubLoginService.Endpoints.GITHUB;
        var config = DistributionCoordinatorConfig.builder().host("127.0.0.1").port(0).clock(now::get)
                .cacheDir(root.resolve("cache")).jdbcUrl("jdbc:hsqldb:file:" + root.resolve("accounts") + ";shutdown=true").build();
        try (var server = new DistributionCoordinatorServer(config, UnaryOperator.identity(), DistributionCoordinatorVerticle.MAX_BODY_BYTES,
                now::get, provider); var input = new BufferedReader(new InputStreamReader(System.in))) {
            server.start();
            if (args.length > 3 && Boolean.parseBoolean(args[3])) {
                try (var db = java.sql.DriverManager.getConnection(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword());
                     var statement = db.createStatement()) {
                    statement.executeUpdate("UPDATE dist_auth_settings SET registration_enabled = FALSE WHERE singleton_id = 1");
                }
            }
            System.out.println("READY " + server.baseUrl());
            for (String command; (command = input.readLine()) != null && !command.equals("stop"); ) {
                if (!command.startsWith("advance ")) throw new IllegalArgumentException("Invalid clock command");
                long delta = Long.parseLong(command.substring(8));
                if (delta < 0) throw new IllegalArgumentException("Clock cannot move backwards");
                long time = now.addAndGet(delta);
                server.processAuthenticationExpiry();
                System.out.println("ACK " + time);
            }
        }
    }
}
