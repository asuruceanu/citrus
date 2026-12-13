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

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandLineOptionsTest {

    private final CommandLineOptions options = CommandLineOptions.builder("Usage: tool [options]")
            .value("port", 'p', "The port")
            .value("auth-token", null, "The token")
            .flag("help", 'h', "Show help")
            .build();

    private String error(String... args) {
        return assertThrows(IllegalArgumentException.class, () -> options.parse(List.of(args))).getMessage();
    }

    @Test
    void shouldParseLongAndShortForms() {
        for (List<String> args : List.of(List.of("--port=1"), List.of("--port", "1"), List.of("-p", "1"),
                List.of("-p=1"))) {
            assertEquals(1, options.parse(args).intValue("port", 0), args.toString());
        }
    }

    @Test
    void shouldLetLastOccurrenceWin() {
        assertEquals(2, options.parse(List.of("--port", "1", "--port", "2")).intValue("port", 0));
    }

    @Test
    void shouldAcceptDashValueWithEquals() {
        assertEquals("-abc", options.parse(List.of("--auth-token=-abc")).value("auth-token"));
    }

    @Test
    void shouldRejectMissingValue() {
        assertEquals("Missing parameter value for --port option", error("--port"));
        assertEquals("Missing parameter value for --port option", error("--port", "--help"));
    }

    @Test
    void shouldRejectUnknownOption() {
        assertEquals("Unknown option: --nope", error("--nope"));
        assertEquals("Unknown option: -x", error("-x"));
    }

    @Test
    void shouldRejectPositionalArgument() {
        assertEquals("Unexpected argument: foo", error("foo"));
    }

    @Test
    void shouldRejectValueOnFlag() {
        assertEquals("Option --help does not take a value", error("--help=true"));
    }

    @Test
    void shouldRejectNonNumericInt() {
        CommandLineOptions.Parsed parsed = options.parse(List.of("--port", "abc"));
        assertEquals("Invalid value for --port option: abc",
                assertThrows(IllegalArgumentException.class, () -> parsed.intValue("port", 0)).getMessage());
    }

    @Test
    void shouldReturnDefaultsWhenAbsent() {
        CommandLineOptions.Parsed parsed = options.parse(List.of());
        assertNull(parsed.value("port"));
        assertFalse(parsed.flag("help"));
        assertEquals(8765, parsed.intValue("port", 8765));
    }

    @Test
    void shouldParseFlags() {
        assertTrue(options.parse(List.of("-h")).flag("help"));
        assertTrue(options.parse(List.of("--help")).flag("help"));
    }

    @Test
    void shouldExposeValueOptionTokens() {
        assertEquals(Set.of("--port", "-p", "--auth-token"), options.valueOptionTokens());
    }

    @Test
    void shouldRenderUsage() {
        String usage = options.usage();
        assertTrue(usage.startsWith("Usage: tool [options]"), usage);
        assertTrue(usage.contains("  -p, --port <value>  The port"), usage);
        assertTrue(usage.contains("      --auth-token <value>  The token"), usage);
        assertTrue(usage.contains("  -h, --help  Show help"), usage);
    }
}
