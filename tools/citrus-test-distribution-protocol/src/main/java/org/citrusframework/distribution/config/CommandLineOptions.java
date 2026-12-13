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

package org.citrusframework.distribution.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Minimal command line parser shared by the Test Distribution coordinator and worker entry points.
 * <p>
 * Value options are accepted as {@code --name value}, {@code --name=value}, {@code -x value} and {@code -x=value};
 * flags as {@code --name} or {@code -x}. A value starting with {@code -} is only accepted with {@code =}.
 * When an option is given several times the last occurrence wins. All failures are
 * {@link IllegalArgumentException}s.
 */
public final class CommandLineOptions {

    private final String usageLine;
    private final List<Definition> definitions;

    private CommandLineOptions(String usageLine, List<Definition> definitions) {
        this.usageLine = usageLine;
        this.definitions = definitions;
    }

    public static Builder builder(String usageLine) {
        return new Builder(usageLine);
    }

    /**
     * Parses the given arguments.
     */
    public Parsed parse(List<String> args) {
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (!arg.startsWith("-") || arg.equals("-") || arg.equals("--")) {
                throw new IllegalArgumentException("Unexpected argument: " + arg);
            }

            String token = arg;
            String inlineValue = null;
            int eq = arg.indexOf('=');
            if (eq > 0) {
                token = arg.substring(0, eq);
                inlineValue = arg.substring(eq + 1);
            }

            Definition definition = find(token);
            if (definition == null) {
                throw new IllegalArgumentException("Unknown option: " + token);
            }

            if (!definition.takesValue) {
                if (inlineValue != null) {
                    throw new IllegalArgumentException("Option " + token + " does not take a value");
                }
                values.put(definition.longName, "true");
                continue;
            }

            String value = inlineValue;
            if (value == null) {
                if (i + 1 >= args.size() || args.get(i + 1).startsWith("-")) {
                    throw new IllegalArgumentException("Missing parameter value for " + token + " option");
                }
                value = args.get(++i);
            }
            values.put(definition.longName, value);
        }
        return new Parsed(values);
    }

    /**
     * Long ({@code --name}) and short ({@code -x}) tokens of all options that take a value.
     */
    public Set<String> valueOptionTokens() {
        Set<String> tokens = new LinkedHashSet<>();
        for (Definition definition : definitions) {
            if (definition.takesValue) {
                tokens.add("--" + definition.longName);
                if (definition.shortName != null) {
                    tokens.add("-" + definition.shortName);
                }
            }
        }
        return tokens;
    }

    /**
     * The usage line followed by one line per option.
     */
    public String usage() {
        StringBuilder usage = new StringBuilder(usageLine).append(System.lineSeparator());
        for (Definition definition : definitions) {
            usage.append("  ")
                    .append(definition.shortName != null ? "-" + definition.shortName + ", " : "    ")
                    .append("--").append(definition.longName)
                    .append(definition.takesValue ? " <value>" : "")
                    .append("  ").append(definition.description)
                    .append(System.lineSeparator());
        }
        return usage.toString();
    }

    private Definition find(String token) {
        for (Definition definition : definitions) {
            if (token.equals("--" + definition.longName)
                    || (definition.shortName != null && token.equals("-" + definition.shortName))) {
                return definition;
            }
        }
        return null;
    }

    private record Definition(String longName, Character shortName, String description, boolean takesValue) {
    }

    public static final class Builder {

        private final String usageLine;
        private final List<Definition> definitions = new ArrayList<>();

        private Builder(String usageLine) {
            this.usageLine = Objects.requireNonNull(usageLine, "usageLine");
        }

        /** Adds an option that takes a value. */
        public Builder value(String longName, Character shortName, String description) {
            definitions.add(new Definition(longName, shortName, description, true));
            return this;
        }

        /** Adds an option without a value. */
        public Builder flag(String longName, Character shortName, String description) {
            definitions.add(new Definition(longName, shortName, description, false));
            return this;
        }

        public CommandLineOptions build() {
            return new CommandLineOptions(usageLine, List.copyOf(definitions));
        }
    }

    /**
     * The result of {@link #parse(List)}.
     */
    public static final class Parsed {

        private final Map<String, String> values;

        private Parsed(Map<String, String> values) {
            this.values = values;
        }

        /** The value of the option, or {@code null} when absent. */
        public String value(String longName) {
            return values.get(longName);
        }

        public boolean flag(String longName) {
            return values.containsKey(longName);
        }

        public int intValue(String longName, int defaultValue) {
            String raw = values.get(longName);
            if (raw == null) {
                return defaultValue;
            }
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid value for --" + longName + " option: " + raw, e);
            }
        }
    }
}
