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

package org.citrusframework.mvn.distribution;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * What a Maven build reports, without times: each test, the result of each module, and the failures with the resume
 * hint. {@link SampleMavenBuild} wrote the log next to the project.
 */
record BuildReports(List<TestResult> tests, List<String> modules, List<String> failures) {

    private static final Pattern MODULE_RESULT = Pattern.compile("\\[INFO] (.+?) \\.+ (SUCCESS|FAILURE|SKIPPED).*");

    static BuildReports of(Path project) throws Exception {
        List<TestResult> tests = new ArrayList<>();
        try (Stream<Path> files = Files.walk(project)) {
            for (Path file : files.filter(f -> f.getFileName().toString().matches("TEST-.*\\.xml")).toList()) {
                String module = project.relativize(file).getName(0).toString();
                NodeList cases = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile())
                        .getElementsByTagName("testcase");
                for (int i = 0; i < cases.getLength(); i++) {
                    tests.add(TestResult.of(module, (Element) cases.item(i)));
                }
            }
        }
        tests.sort(Comparator.comparing(TestResult::toString));

        String log = Files.readString(project.resolveSibling("build.log"));
        List<String> modules = log.substring(log.indexOf("Reactor Summary")).lines()
                .map(MODULE_RESULT::matcher).filter(Matcher::matches)
                .map(line -> line.group(1) + " " + line.group(2)).toList();
        List<String> failures = log.lines()
                .filter(line -> line.contains("Failed to execute goal") || line.contains(" -rf :")).toList();
        return new BuildReports(tests, modules, failures);
    }

    List<String> testNames() {
        return tests.stream().map(TestResult::className).toList();
    }

    record TestResult(String module, String className, String name, String status, String failureType,
                      String failureMessage, String output) {

        static TestResult of(String module, Element test) {
            Element problem = null;
            for (String kind : List.of("failure", "error", "skipped")) {
                if (test.getElementsByTagName(kind).item(0) instanceof Element element) {
                    problem = element;
                }
            }
            return new TestResult(module, test.getAttribute("classname"), test.getAttribute("name"),
                    problem == null ? "passed" : problem.getTagName(),
                    problem == null ? null : problem.getAttribute("type"),
                    problem == null ? null : problem.getAttribute("message"),
                    text(test, "system-out") + text(test, "system-err"));
        }

        private static String text(Element test, String tag) {
            return test.getElementsByTagName(tag).item(0) instanceof Element output ? output.getTextContent() : "";
        }
    }
}
