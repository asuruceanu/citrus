import importlib.util
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPT = os.path.normpath(os.path.join(os.path.dirname(__file__), "..", "test-shards.py"))
ROOT = os.path.normpath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))


def load_module():
    spec = importlib.util.spec_from_file_location("test_shards", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def run_script(*args, env=None):
    merged = {k: v for k, v in os.environ.items() if k != "GITHUB_STEP_SUMMARY"}
    if env:
        merged.update(env)
    return subprocess.run(
        [sys.executable, "-I", SCRIPT, *args],
        cwd=ROOT, capture_output=True, text=True, env=merged,
    )


class WindowsShardsTest(unittest.TestCase):
    def test_impacted_file_output_unchanged(self):
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as f:
            f.write("core/citrus-api\n")
            impacted = f.name
        try:
            result = run_script(impacted)
        finally:
            os.unlink(impacted)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            result.stdout.strip(),
            json.dumps({"include": [{"shard": "core", "modules": "core/citrus-api"}]}),
        )

    def test_windows_excludes_and_splits_tiers(self):
        result = run_script("--windows")
        self.assertEqual(result.returncode, 0, result.stderr)
        matrix = json.loads(result.stdout)["include"]
        shards = {entry["shard"]: entry for entry in matrix}
        units = shards["unit-only"]
        self.assertEqual(units["modules"], "connectors/citrus-playwright")
        self.assertEqual(units["maven_args"], "-Dskip.integration.tests=true")
        for entry in matrix:
            self.assertNotIn("connectors/citrus-testcontainers", entry["modules"])
            self.assertNotIn("tools/cucumber-steps/citrus-cucumber-jdbc", entry["modules"])
            if entry["shard"] != "unit-only":
                self.assertEqual(entry["maven_args"], "")
        camel = shards["camel"]
        self.assertEqual(camel["modules"], "endpoints/citrus-camel")

    def test_windows_without_summary_file(self):
        result = run_script("--windows")
        self.assertEqual(result.returncode, 0, result.stderr)
        json.loads(result.stdout)

    def test_windows_summary_lists_reasons(self):
        with tempfile.NamedTemporaryFile("w", suffix=".md", delete=False) as f:
            summary = f.name
        try:
            result = run_script("--windows", env={"GITHUB_STEP_SUMMARY": summary})
            self.assertEqual(result.returncode, 0, result.stderr)
            with open(summary, encoding="utf-8") as handle:
                text = handle.read()
            self.assertIn("connectors/citrus-testcontainers", text)
            self.assertIn("connectors/citrus-playwright", text)
            self.assertIn("Linux containers", text)
        finally:
            os.unlink(summary)

    def test_windows_rejects_impacted_file(self):
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as f:
            f.write("core/citrus-api\n")
            impacted = f.name
        try:
            result = run_script("--windows", impacted)
        finally:
            os.unlink(impacted)
        self.assertNotEqual(result.returncode, 0)

    def test_rejects_unknown_tier_module(self):
        module = load_module()
        module.WINDOWS_EXCLUDED = dict(module.WINDOWS_EXCLUDED, **{"core/no-such-module": "stale"})
        with self.assertRaises(ValueError):
            module.validate_windows_tiers([
                "core/citrus-api",
                "connectors/citrus-testcontainers",
                "tools/cucumber-steps/citrus-cucumber-testcontainers",
                "tools/cucumber-steps/citrus-cucumber-jdbc",
                "connectors/citrus-playwright",
            ])


POM = """<project xmlns="http://maven.apache.org/POM/4.0.0"><packaging>{packaging}</packaging>
<modules>{modules}</modules></project>"""

# Stands in for Maven: answers the version question, records every other call and can fail or report a failed test.
FAKE_MAVEN = """#!/bin/sh
case " $* " in *" help:evaluate "*) printf 1.0; exit 0 ;; esac
record=$(mktemp "$RECORDS/call.XXXXXX")
printf '%s\\n' "secret=${CTD_SHARD_BUILD_SECRET:-}" "basedir=${MAVEN_BASEDIR:-}" "$@" > "$record"
[ ! -f "${MAVEN_BASEDIR:-}/tools/jbang/dist/CitrusJBang.java" ] || echo JBANG_SCRIPT=found >> "$record"
case " $* " in *" -pl ${FAIL_MODULE:-none} "*) exit 1 ;; esac
if [ -n "${FAILED_TEST_MODULE:-}" ]; then
    mkdir -p "$FAILED_TEST_MODULE/target/surefire-reports"
    printf '<testsuite name="A" tests="1" failures="1" errors="0"/>' \\
        > "$FAILED_TEST_MODULE/target/surefire-reports/TEST-A.xml"
fi
"""


class LaunchTest(unittest.TestCase):
    """Runs run-tests.sh and the shard launcher in a small copy of the repository, without Maven or Docker."""

    def setUp(self):
        self.repo = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.repo)
        self.records = os.path.join(self.repo, "records")
        os.mkdir(self.records)
        self.write("pom.xml", POM.format(packaging="pom", modules="<module>core/a</module><module>endpoints/b</module>"))
        for module in ("core/a", "endpoints/b"):
            self.write(module + "/pom.xml", POM.format(packaging="jar", modules=""))
        self.write("mvnw", FAKE_MAVEN)
        self.write(".mvn/extensions.xml", "<extensions>\n</extensions>\n")
        self.docker = "tools/citrus-test-distribution/docker"
        for source in (self.docker + "/run-tests.sh", self.docker + "/bootstrap-maven-extension.sh",
                       ".github/scripts/test-shards.py"):
            target = os.path.join(self.repo, source)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            shutil.copy(os.path.join(ROOT, source), target)

    def write(self, path, text):
        target = os.path.join(self.repo, path)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as handle:
            handle.write(text)
        os.chmod(target, 0o755)

    def run_tests(self, *args, **env):
        merged = {k: v for k, v in os.environ.items() if k != "CTD_SHARD_BUILD_SECRET"}
        merged.update(env, RECORDS=self.records, HOME="/home/tester", CITRUS_DIST_COORDINATOR_URL="https://coordinator.test")
        return subprocess.run([os.path.join(self.repo, self.docker, "run-tests.sh"), *args],
                              cwd=self.repo, capture_output=True, text=True, env=merged)

    def recorded(self):
        for name in os.listdir(self.records):
            with open(os.path.join(self.records, name), encoding="utf-8") as handle:
                yield handle.read().splitlines()

    def calls(self):
        """Maps the module list of each shard's Maven call to all of its recorded lines."""
        return {lines[lines.index("-pl") + 1]: lines for lines in self.recorded() if "verify" in lines}

    def value(self, lines, prefix):
        return [line[len(prefix):] for line in lines if line.startswith(prefix)]

    def test_shards_without_a_pool_use_the_connected_workers(self):
        result = self.run_tests("-shards", "--", "-Dextra=1")
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls()
        self.assertEqual(set(calls), {"core/a", "endpoints/b"})
        groups = set()
        for modules, shard in (("core/a", "core"), ("endpoints/b", "endpoints")):
            lines = calls[modules]
            self.assertEqual(self.value(lines, "-Dcitrus.test.distribution.poolId="), [])
            self.assertEqual(self.value(lines, "secret="), [""])
            self.assertEqual(self.value(lines, "-Dcitrus.test.distribution.projectName="), [shard])
            self.assertIn("-Dcitrus.test.distribution.enabled=true", lines)
            self.assertIn("-Dcitrus.test.distribution.coordinatorUrl=https://coordinator.test", lines)
            self.assertIn("-Dextra=1", lines)
            groups.update(self.value(lines, "-Dcitrus.test.distribution.runGroup="))
        self.assertEqual(len(groups), 1)

    def test_shards_install_everything_once_and_reuse_it(self):
        self.assertEqual(self.run_tests("-shards").returncode, 0)
        host_cache = "-Dmaven.repo.local.tail=/home/tester/.m2/repository"
        installs = [lines for lines in self.recorded() if "install" in lines]
        self.assertEqual(len(installs), 1)
        self.assertNotIn("-T", installs[0])
        self.assertIn("-DskipTests", installs[0])
        self.assertIn(host_cache, installs[0])
        # Modules load the Mockito agent by its path in the checkout's repository, never from the host cache.
        agents = [lines for lines in self.recorded() if "dependency:copy-dependencies" in lines]
        self.assertEqual(len(agents), 1)
        repository = self.value(installs[0], "-Dmaven.repo.local=")
        self.assertEqual(self.value(agents[0], "-DoutputDirectory="), repository)
        for lines in self.calls().values():
            self.assertEqual(self.value(lines, "-Dmaven.repo.local="), repository)
            self.assertIn(host_cache, lines)
            self.assertIn("-Dmaven.compiler.useIncrementalCompilation=false", lines)

    def test_shards_let_a_given_option_override_a_default(self):
        option = "-Dcitrus.test.distribution.minRemoteDurationMs="
        for selection in ((), ("pool1",)):
            self.assertEqual(self.run_tests("-shards", *selection, "--", option + "5000").returncode, 0)
        for lines in self.calls().values():
            self.assertEqual(self.value(lines, option), ["2000", "5000"])

    def test_shards_run_tests_shorter_than_two_seconds_on_the_host(self):
        option = "-Dcitrus.test.distribution.minRemoteDurationMs="
        self.assertEqual(self.run_tests("-shards").returncode, 0)
        for lines in self.calls().values():
            self.assertEqual(self.value(lines, option), ["2000"])

    def test_shards_wait_for_a_busy_coordinator(self):
        self.assertEqual(self.run_tests("-shards").returncode, 0)
        for lines in self.calls().values():
            self.assertEqual(self.value(lines, "-Dcitrus.test.distribution.connectTimeoutMs="), ["15000"])

    def test_the_build_finds_the_jbang_script_below_the_maven_base_directory(self):
        self.write("tools/jbang/dist/CitrusJBang.java", "// the script\n")
        for mode in ("-shards", "-all"):
            self.run_tests(mode)
        bases = [lines for lines in self.recorded() if "verify" in lines]
        self.assertEqual(len(bases), 3)
        for lines in bases:
            self.assertIn("JBANG_SCRIPT=found", lines)
            # The ls command of Citrus lists every process with this name in its command line.
            self.assertFalse([line for line in lines if "CitrusJBang" in line])
        self.assertTrue(os.path.exists(os.path.join(self.repo, "tools/jbang/dist/CitrusJBang.java")))

    def test_shards_alone_is_enough(self):
        self.assertEqual(self.run_tests("-shards").returncode, 0)
        self.assertEqual(set(self.calls()), {"core/a", "endpoints/b"})

    def test_shards_with_a_pool_select_it_and_share_one_secret(self):
        result = self.run_tests("-shards", "pool1")
        self.assertEqual(result.returncode, 0, result.stderr)
        secrets = set()
        for lines in self.calls().values():
            self.assertEqual(self.value(lines, "-Dcitrus.test.distribution.poolId="), ["pool1"])
            secrets.update(self.value(lines, "secret="))
        self.assertEqual(len(secrets), 1)
        self.assertGreater(len(secrets.pop()), 40)

    def test_shards_name_each_shard_result(self):
        result = self.run_tests("-shards", FAIL_MODULE="endpoints/b")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(set(self.calls()), {"core/a", "endpoints/b"})
        self.assertIn("Shard core: Maven succeeded", result.stdout)
        self.assertIn("Shard endpoints: Maven failed", result.stdout)

    def test_a_failed_test_fails_the_shard_run(self):
        result = self.run_tests("-shards", FAILED_TEST_MODULE="core/a")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("core/a/target/surefire-reports/TEST-A.xml", result.stderr)

    def test_shards_refuse_a_second_mode_an_empty_pool_and_a_name(self):
        for args in (("-shards", "-all"), ("-shards", ""), ("-shards", "-name", "x"), ("-all", "-shards")):
            result = self.run_tests(*args)
            self.assertEqual(result.returncode, 2, args)
            self.assertIn("Usage:", result.stderr)
        self.assertEqual(self.calls(), {})


if __name__ == "__main__":
    unittest.main()
