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
import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.citrusframework.distribution.store.JdbcAccountStore;

/** Adapts FX Citrus Simulator's UserService (5ab55399e) to the coordinator's transactional account store. */
public final class AccountService {
    private static final String EMAIL_ATOM = "[\\p{L}\\p{N}!#$%&'*+/=?^_`{|}~-]+";
    private static final String DOMAIN_LABEL = "[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]{0,61}[\\p{L}\\p{N}])?";
    private static final Pattern EMAIL = Pattern.compile(EMAIL_ATOM + "(?:\\." + EMAIL_ATOM + ")*@"
            + DOMAIN_LABEL + "(?:\\." + DOMAIN_LABEL + ")*");
    private final JdbcAccountStore accounts;

    public AccountService(JdbcAccountStore accounts) {
        this.accounts = accounts;
    }

    public boolean isSetup() {
        return accounts.setupComplete();
    }

    public Optional<JdbcAccountStore.Registration> createInitialAdmin(String email, String password, String first, String last) {
        if (isSetup()) {
            return Optional.empty();
        }
        validateRegistration(email, password);
        return accounts.createFirstAdmin(email, password, name("firstName", first), name("lastName", last));
    }

    public boolean registrationEnabled() {
        return accounts.registrationEnabled();
    }

    public Optional<JdbcAccountStore.Registration> registerMember(String email, String password, String first, String last) {
        if (!isSetup() || !registrationEnabled()) {
            return Optional.empty();
        }
        validateRegistration(email, password);
        return accounts.registerMember(email, password, name("firstName", first), name("lastName", last));
    }

    public Optional<String> verifyPassword(String email, String password) {
        if (email == null || password == null || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            return Optional.empty();
        }
        return accounts.verifyPassword(email, password);
    }

    public void saveProfile(String accountId, String first, String last) {
        accounts.saveProfile(accountId, name("firstName", first), name("lastName", last));
    }

    public boolean changePassword(String accountId, String current, String replacement) {
        LocalPasswordPolicy.validate(replacement);
        return accounts.changePassword(accountId, current, replacement);
    }

    public List<JdbcAccountStore.User> users(String actor) {
        return accounts.users(actor);
    }

    public JdbcAccountStore.User editUser(String actor, String id, String first, String last, Set<String> roles,
                                          Boolean activated, String password) {
        JdbcAccountStore.Role role = null;
        if (roles != null) {
            if (roles.size() != 1) {
                throw new IllegalArgumentException("Expected one instance role");
            }
            role = JdbcAccountStore.Role.valueOf(roles.iterator().next().replaceFirst("^ROLE_", ""));
        }
        return accounts.editUser(actor, id, first == null ? null : name("firstName", first), last == null ? null : name("lastName", last),
                role, activated, password);
    }

    public void updateAccess(String actorId, String accountId, JdbcAccountStore.Role role, boolean active) {
        accounts.updateAccess(actorId, accountId, role, active);
    }

    public void deleteAccount(String actorId, String accountId) {
        accounts.deleteAccount(actorId, accountId);
    }

    private static void validateRegistration(String email, String password) {
        if (email == null || email.length() < 5 || email.strip().toLowerCase(java.util.Locale.ROOT).length() > 254 || !EMAIL.matcher(email).matches()) {
            throw new InvalidAccountField("email", "Enter a valid email address.");
        }
        LocalPasswordPolicy.validate(password);
    }

    private static String name(String field, String value) {
        if (value != null && value.length() > 50) {
            throw new InvalidAccountField(field, "Use 50 characters or fewer for this name.");
        }
        return value == null ? "" : value;
    }
}
