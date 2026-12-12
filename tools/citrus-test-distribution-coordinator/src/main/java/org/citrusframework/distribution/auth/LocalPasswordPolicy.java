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
import java.util.regex.Pattern;

/** Requirements for creating or replacing a local account password. */
public final class LocalPasswordPolicy {
    private static final Pattern UPPER = Pattern.compile("\\p{Lu}");
    private static final Pattern LOWER = Pattern.compile("\\p{Ll}");
    private static final Pattern DIGIT = Pattern.compile("\\p{Nd}");
    private static final Pattern SYMBOL = Pattern.compile("[\\p{P}\\p{S}]");

    private LocalPasswordPolicy() {
    }

    public static final class InvalidPassword extends IllegalArgumentException {
        private InvalidPassword(String message) {
            super(message);
        }
    }

    public static void validate(String password) {
        if (password == null || password.codePointCount(0, password.length()) < 15
                || !UPPER.matcher(password).find() || !LOWER.matcher(password).find()
                || !DIGIT.matcher(password).find() || !SYMBOL.matcher(password).find()) {
            throw new InvalidPassword("Use at least 15 characters, including uppercase and lowercase letters, a number and a symbol.");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new InvalidPassword("Choose a shorter password. Some characters take up more space than others.");
        }
    }
}
