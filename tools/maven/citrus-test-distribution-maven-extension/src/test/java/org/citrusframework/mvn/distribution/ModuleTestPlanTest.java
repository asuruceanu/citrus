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

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.codehaus.plexus.util.xml.Xpp3DomBuilder;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.citrusframework.mvn.distribution.ModuleTestPlan.Mode.BESIDE;
import static org.citrusframework.mvn.distribution.ModuleTestPlan.Mode.SPLIT;
import static org.citrusframework.mvn.distribution.ModuleTestPlan.Mode.USUAL_ORDER;

class ModuleTestPlanTest {

    private static final String APACHE = "org.apache.maven.plugins";
    static final String OUTPUT_DIRECTORY = "/module/target/classes";
    private static final String LAUNCHER = """
            <manifestclasspath property='launcher.classpath' jarfile='/module/target/app.jar'>
              <classpath>
                <pathelement location='/module/target/lib/app.jar'/>
                <fileset dir='/module/target/lib' includes='*.jar' excludes='app.jar'/>
              </classpath>
            </manifestclasspath>
            <jar destfile='/module/target/app.jar' whenmanifestonly='create'>
              <manifest>
                <attribute name='Class-Path' value='${launcher.classpath}'/>
              </manifest>
            </jar>""";
    private static final String OUTPUTS = "maven-surefire-plugin:systemPropertyVariables/citrus.test.distribution.outputs";

    @Test
    void jarModuleIsSplit() {
        ModuleTestPlan plan = plan(List.of(resources(), compile(), testCompile(), surefire(), jar(), source(), javadoc(),
                integrationTest(), verify()), Map.of());

        assertThat(plan.mode()).isEqualTo(SPLIT);
        assertThat(goals(plan.foreground()))
                .containsExactly("resources", "compile", "testCompile", "jar", "jar-no-fork", "jar");
        assertThat(goals(plan.background())).containsExactly("test", "integration-test", "verify");
        assertThat(plan.reason()).isNull();
    }

    @Test
    void stepsBeforeSurefireInTheTestPhaseStayInFront() {
        ModuleTestPlan plan = plan(List.of(sample("prepare", "test"), surefire()), Map.of());

        assertThat(plan.mode()).isEqualTo(SPLIT);
        assertThat(goals(plan.foreground())).containsExactly("prepare");
        assertThat(goals(plan.background())).containsExactly("test");
    }

    @Test
    void moduleWithOnlyFailsafeMayPackageAnything() {
        ModuleTestPlan plan = plan(List.of(antrun("package"), integrationTest(), verify()), Map.of());

        assertThat(plan.mode()).isEqualTo(SPLIT);
        assertThat(goals(plan.foreground())).containsExactly("run");
        assertThat(goals(plan.background())).containsExactly("integration-test", "verify");
    }

    @Test
    void moduleWithoutTestStepsRunsBeside() {
        List<MojoExecution> steps = List.of(resources(), compile(), antrun("package"), antrun("verify"));

        ModuleTestPlan plan = plan(steps, Map.of());

        assertThat(plan.mode()).isEqualTo(BESIDE);
        assertThat(plan.foreground()).containsExactlyElementsOf(steps);
        assertThat(plan.background()).isEmpty();
        assertThat(plan.reason()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", " "})
    void noDeclaredWorkerOutputsIsSplit(String outputs) {
        assertThat(plan(List.of(surefire()), Map.of(OUTPUTS, outputs)).mode()).isEqualTo(SPLIT);
    }

    @ParameterizedTest
    @MethodSource
    void keepsTheUsualOrder(List<MojoExecution> steps, Map<String, String> changedParameters, String expectedReason) {
        ModuleTestPlan plan = plan(steps, changedParameters);

        assertThat(plan.mode()).isEqualTo(USUAL_ORDER);
        assertThat(plan.reason()).isEqualTo(expectedReason);
        assertThat(plan.foreground()).containsExactlyElementsOf(steps);
        assertThat(plan.background()).isEmpty();
    }

    static Stream<Arguments> keepsTheUsualOrder() {
        MojoExecution unsafe = sample("generate", "compile");
        unsafe.getMojoDescriptor().setThreadSafe(false);
        MojoExecution aggregator = sample("collect", "compile");
        aggregator.getMojoDescriptor().setAggregator(true);
        MojoExecution forking = sample("fork", "compile");
        forking.setForkedExecutions("sample:module:1", List.of(compile()));

        Stream<Arguments> forkCounts = Stream.of("0", "2", "1C", "${x}", null).map(value -> {
            Map<String, String> changed = new HashMap<>();
            changed.put("maven-surefire-plugin:forkCount", value);
            return Arguments.of(List.of(surefire()), changed,
                    "maven-surefire-plugin:3.5.6:test uses forkCount " + value);
        });
        return Stream.concat(Stream.of(
                Arguments.of(List.of(unsafe), Map.of(), "sample-plugin:1:generate is not marked thread-safe"),
                Arguments.of(List.of(aggregator), Map.of(), "sample-plugin:1:collect works on several modules"),
                Arguments.of(List.of(forking), Map.of(), "sample-plugin:1:fork starts another Maven lifecycle"),
                Arguments.of(List.of(surefire(), antrun("package")), Map.of(),
                        "maven-antrun-plugin:3.2.0:run in package may need test results"),
                Arguments.of(List.of(surefire(), antrun("prepare-package")), Map.of(),
                        "maven-antrun-plugin:3.2.0:run in prepare-package may need test results"),
                Arguments.of(List.of(surefire(), antrun("test")), Map.of(),
                        "maven-antrun-plugin:3.2.0:run in test may change files other modules use"),
                Arguments.of(List.of(surefire(), antrun("pre-integration-test")), Map.of(),
                        "maven-antrun-plugin:3.2.0:run in pre-integration-test may change files other modules use"),
                Arguments.of(List.of(surefire(), antrun("post-integration-test")), Map.of(),
                        "maven-antrun-plugin:3.2.0:run in post-integration-test may change files other modules use"),
                Arguments.of(List.of(surefire(), antrun("verify")), Map.of(),
                        "maven-antrun-plugin:3.2.0:run in verify may change files other modules use"),
                Arguments.of(List.of(surefire(), step("maven-jar-plugin", "3.5.1", "jar", "verify")), Map.of(),
                        "maven-jar-plugin:3.5.1:jar in verify may change files other modules use"),
                Arguments.of(List.of(surefire(), step("maven-jar-plugin", "3.9.9", "jar", "package")), Map.of(),
                        "maven-jar-plugin:3.9.9 is not a verified version"),
                Arguments.of(List.of(surefire(), jar()), Map.of("maven-jar-plugin:classesDirectory", "/module/other"),
                        "maven-jar-plugin:3.5.1:jar has its own classesDirectory"),
                Arguments.of(List.of(surefire(), jar()), Map.of("maven-jar-plugin:archive/manifestFile", "MANIFEST.MF"),
                        "maven-jar-plugin:3.5.1:jar has its own manifestFile"),
                Arguments.of(List.of(surefire()), Map.of(OUTPUTS, "target/out"),
                        "maven-surefire-plugin:3.5.6:test declares worker outputs"),
                Arguments.of(List.of(integrationTest()), Map.of("maven-failsafe-plugin:forkCount", "2"),
                        "maven-failsafe-plugin:3.5.6:integration-test uses forkCount 2"),
                Arguments.of(List.of(step("maven-failsafe-plugin", "3.5.6", "integration-test", "test")), Map.of(),
                        "maven-failsafe-plugin:3.5.6:integration-test in test may change files other modules use")
        ), forkCounts);
    }

    @Test
    void launcherJarIsBuiltBeforeTheTestsEnd() {
        MojoExecution emptyFolder = script("prepare-package", "<delete dir='/module/target/lib'/>");
        MojoExecution launcher = script("package", LAUNCHER);

        ModuleTestPlan plan = plan(List.of(surefire(), emptyFolder, jar(), copyDependencies(), launcher), Map.of());

        assertThat(plan.reason()).isNull();
        assertThat(plan.mode()).isEqualTo(SPLIT);
        assertThat(plan.foreground()).hasSize(4).endsWith(launcher);
        assertThat(goals(plan.background())).containsExactly("test");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "<copy todir='/module/target/lib'/>",
            "<delete dir='/module/target'/>",
            "<delete dir='/module/target/surefire-reports'/>",
            "<delete dir='/module/target/lib/../surefire-reports'/>",
            "<delete dir='target/lib'/>",
            "<jar destfile='/module/target/a.jar' basedir='/module/target/surefire-reports'/>",
            "<jar destfile='/other/a.jar'/>",
            "<jar destfile='/module/target/a.jar'><fileset dir='/module/target'/></jar>",
            "<jar destfile='/module/target/a.jar'><zipfileset src='/module/target/lib/b.jar'/></jar>",
            "<jar destfile='/module/target/a.jar'/><exec executable='report'/>"})
    void otherScriptsMayNeedTestResults(String tasks) {
        ModuleTestPlan plan = plan(List.of(surefire(), copyDependencies(), script("package", tasks)), Map.of());

        assertThat(plan.mode()).isEqualTo(USUAL_ORDER);
        assertThat(plan.reason()).isEqualTo("maven-antrun-plugin:3.2.0:run in package may need test results");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/module/target", "/module/target/classes", "/other/lib"})
    void librariesNeedAFolderOfTheirOwn(String folder) {
        ModuleTestPlan plan = plan(List.of(surefire(), copyDependencies()),
                Map.of("maven-dependency-plugin:outputDirectory", folder));

        assertThat(plan.mode()).isEqualTo(USUAL_ORDER);
        assertThat(plan.reason()).isEqualTo("maven-dependency-plugin:3.11.0:copy-dependencies "
                + "does not copy to a folder of its own in the build directory");
    }

    @Test
    void ourOwnPluginVersionsAreVerified() throws Exception {
        Model model;
        try (InputStream pom = getClass().getResourceAsStream("/background-project/pom.xml")) {
            model = new MavenXpp3Reader().read(pom);
        }
        Map<String, String> versions = new HashMap<>();
        for (Plugin plugin : model.getBuild().getPluginManagement().getPlugins()) {
            versions.put(plugin.getArtifactId(), plugin.getVersion());
        }

        Stream.of(jar(), source(), javadoc(), copyDependencies(), surefire(), integrationTest(), verify()).forEach(verified -> {
            MojoExecution ours = step(verified.getArtifactId(), versions.get(verified.getArtifactId()),
                    verified.getGoal(), verified.getLifecyclePhase());
            assertThat(VerifiedSteps.problemWith(ours, List.of(ours), OUTPUT_DIRECTORY, parameters(Map.of())))
                    .as("Run BackgroundTestStepsIT with the new version, then add it to VerifiedSteps")
                    .isEmpty();
        });
    }

    private static ModuleTestPlan plan(List<MojoExecution> steps, Map<String, String> changedParameters) {
        return ModuleTestPlan.of(steps, OUTPUT_DIRECTORY, parameters(changedParameters));
    }

    /** The values of an unchanged module, by plugin and parameter path, with the given ones changed. */
    private static ModuleTestPlan.Parameters parameters(Map<String, String> changed) {
        Map<String, String> values = new HashMap<>(Map.of(
                "maven-jar-plugin:classesDirectory", OUTPUT_DIRECTORY,
                "maven-dependency-plugin:outputDirectory", "/module/target/lib",
                "maven-surefire-plugin:forkCount", "1",
                "maven-failsafe-plugin:forkCount", "1"));
        values.putAll(changed);
        return (step, path) -> values.get(step.getArtifactId() + ":" + String.join("/", path));
    }

    private static List<String> goals(List<MojoExecution> steps) {
        return steps.stream().map(MojoExecution::getGoal).toList();
    }

    private static MojoExecution resources() {
        return step("maven-resources-plugin", "3.5.0", "resources", "process-resources");
    }

    static MojoExecution compile() {
        return step("maven-compiler-plugin", "3.16.0", "compile", "compile");
    }

    private static MojoExecution testCompile() {
        return step("maven-compiler-plugin", "3.16.0", "testCompile", "test-compile");
    }

    static MojoExecution surefire() {
        return step("maven-surefire-plugin", "3.5.6", "test", "test");
    }

    static MojoExecution jar() {
        return step("maven-jar-plugin", "3.5.1", "jar", "package");
    }

    private static MojoExecution source() {
        return step("maven-source-plugin", "3.4.0", "jar-no-fork", "package");
    }

    private static MojoExecution javadoc() {
        return step("maven-javadoc-plugin", "3.12.0", "jar", "package");
    }

    private static MojoExecution copyDependencies() {
        return step("maven-dependency-plugin", "3.11.0", "copy-dependencies", "package");
    }

    private static MojoExecution script(String phase, String tasks) {
        MojoExecution step = antrun(phase);
        try {
            step.setConfiguration(Xpp3DomBuilder.build(
                    new StringReader("<configuration><target>" + tasks + "</target></configuration>")));
        } catch (XmlPullParserException | IOException e) {
            throw new IllegalArgumentException(tasks, e);
        }
        return step;
    }

    private static MojoExecution integrationTest() {
        return step("maven-failsafe-plugin", "3.5.6", "integration-test", "integration-test");
    }

    private static MojoExecution verify() {
        return step("maven-failsafe-plugin", "3.5.6", "verify", "verify");
    }

    private static MojoExecution antrun(String phase) {
        return step("maven-antrun-plugin", "3.2.0", "run", phase);
    }

    private static MojoExecution sample(String goal, String phase) {
        return step("sample-plugin", "1", goal, phase);
    }

    private static MojoExecution step(String artifactId, String version, String goal, String phase) {
        PluginDescriptor plugin = new PluginDescriptor();
        plugin.setGroupId(APACHE);
        plugin.setArtifactId(artifactId);
        plugin.setVersion(version);
        MojoDescriptor mojo = new MojoDescriptor();
        mojo.setPluginDescriptor(plugin);
        mojo.setGoal(goal);
        mojo.setThreadSafe(true);
        MojoExecution step = new MojoExecution(mojo, "default-" + goal);
        step.setLifecyclePhase(phase);
        return step;
    }
}
