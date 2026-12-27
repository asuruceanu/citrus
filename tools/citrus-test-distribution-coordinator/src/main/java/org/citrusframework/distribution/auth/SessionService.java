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

package org.citrusframework.distribution.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;

import org.citrusframework.distribution.store.JdbcBrowserSessionStore;

/** Adapts the FX Citrus Simulator login and logout contracts (5ab55399e). JDBC stores only credential digests. */
public final class SessionService {
    public static final Duration REMEMBER_LIFETIME = Duration.ofDays(30);
    private static final long IDLE = Duration.ofMinutes(30).toMillis();
    private static final long CHALLENGE = Duration.ofMinutes(5).toMillis();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final JdbcBrowserSessionStore store;

    public SessionService(JdbcBrowserSessionStore store) {
        this.store = store;
    }

    public record Credentials(String session, String remember) {
        @Override
        public String toString() {
            return "Browser credentials";
        }
    }

    public Credentials login(String email, String password, boolean persistent, String oldSession, String oldRemember) {
        if (email == null || email.isBlank() || password == null || password.isEmpty()
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new JdbcBrowserSessionStore.Unauthorized();
        }
        String session = randomToken();
        String remember = persistent ? randomToken() : null;
        store.login(email, password, digest(session), digest(csrf(session)), digest(remember),
                digest(oldSession), digest(oldRemember), IDLE, REMEMBER_LIFETIME.toMillis());
        return new Credentials(session, remember);
    }

    public JdbcBrowserSessionStore.Account account(String session) {
        if (session == null) {
            throw new JdbcBrowserSessionStore.Unauthorized();
        }
        return store.current(digest(session), csrf(session));
    }

    public void changeRegistration(String session, String csrf, boolean enabled) {
        store.changeRegistration(digest(session), digest(csrf), enabled);
    }

    public void activity(String session, String csrf) {
        store.activityOrLogout(digest(session), digest(csrf), IDLE, false);
    }

    public void logout(String session, String csrf) {
        store.activityOrLogout(digest(session), digest(csrf), IDLE, true);
    }

    public void signOutRemembered(String remember, String challenge) {
        store.signOutRemembered(digest(remember), digest(challenge));
    }

    public String prepareResume(String remember) {
        if (remember == null) {
            return null;
        }
        String challenge = randomToken();
        return store.prepareResume(digest(remember), digest(challenge), CHALLENGE) ? challenge : null;
    }

    public String resume(String remember, String challenge) {
        String session = randomToken();
        store.resume(digest(remember), digest(challenge), digest(session), digest(csrf(session)), IDLE);
        return session;
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64.encodeToString(bytes);
    }

    // A domain-separated digest gives the browser a stable CSRF token without storing its plaintext.
    static String csrf(String session) {
        return digest("ctd-csrf:" + session);
    }

    public static String digest(String value) {
        if (value == null) {
            return null;
        }
        try {
            return BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
