#!/usr/bin/env python3
# ---------------------------------------------------------------------------
# Copyright the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
# ---------------------------------------------------------------------------

"""
Splits the Maven reactor into test shards for the parallel CI build.

Shards follow the repository layout: a module is tested in the shard named
after its top-level directory (endpoints/citrus-http -> endpoints). Two
adjustments keep the shards comparable in size:

- MERGED folds the small foundation directories into `core`.
- SPLIT assigns selected modules to shards using measured reactor wall times.

A new module is placed by the same rule, and a new top-level directory becomes
a shard of its own. Aggregator (pom packaging) modules carry no tests and are
left out.

Usage: test-shards.py [IMPACTED_MODULES_FILE] [--windows]
       test-shards.py --launch-managed POOL [MAVEN_ARGS...]
       test-shards.py --launch-connected [MAVEN_ARGS...]

Without a file (push to main) every module is selected. With a file (pull
request) only the modules listed there are selected: one module path per line,
as written by gitflow-incremental-builder's `gib.logImpactedTo`. A file that
does not exist means gib did not restrict the reactor, so every module is
selected; an empty file means nothing needs testing.

With --windows, every testable module except the excluded tiers is selected
and the matrix entries also carry `maven_args`.

The two --launch options test every module with distribution enabled, one Maven
build per shard at the same time: --launch-managed on the workers of an
on-demand pool, --launch-connected on the workers connected to the coordinator.

Otherwise prints a GitHub Actions matrix as JSON: {"include": [{"shard", "modules"}]}.
Windows entries add "maven_args".
"""

from concurrent.futures import ThreadPoolExecutor
import json
import os
import secrets
import subprocess
import sys
import uuid
import xml.etree.ElementTree as ET

POM_NS = {"m": "http://maven.apache.org/POM/4.0.0"}

# The framework itself: the API and base implementation plus the validators,
# test utilities and catalogs built directly on top of them.
MERGED = {
    "validation": "core",
    "utils": "core",
    "catalog": "core",
}

# Camel occupies a shard by itself. Keep the Codegen reactor chain together
# and move independent endpoint and connector modules into shorter shards.
SPLIT = {
    "endpoints/citrus-camel": "camel",
    "connectors/citrus-playwright": "runtime",
    "endpoints/citrus-grpc": "runtime",
    "endpoints/citrus-vertx": "core",
    "tools/test-api-generator/citrus-openapi-codegen": "core",
    "tools/test-api-generator/citrus-openapi-codegen-maven-plugin": "core",
    "tools/test-api-generator/citrus-test-api-core": "core",
}

# Matrix order, from the foundation outwards; any other shard follows.
LAYERS = ["core", "runtime", "endpoints", "camel", "connectors", "tools"]

# Modules not tested on Windows, with reasons shown in the job summary.
WINDOWS_EXCLUDED = {
    "connectors/citrus-testcontainers": "Tests start Linux containers",
    "tools/cucumber-steps/citrus-cucumber-testcontainers": "Its only test class starts Linux containers",
    "tools/cucumber-steps/citrus-cucumber-jdbc": "Its only test class starts a PostgreSQL container",
}

# Modules run with unit tests only on Windows, in their own shard.
WINDOWS_UNIT_ONLY = {
    "connectors/citrus-playwright": "ITs need downloaded browser runtimes",
}


def read_pom(module_dir):
    return ET.parse(os.path.join(module_dir or ".", "pom.xml")).getroot()


def reactor_modules(module_dir=""):
    """Walks <modules> from the root pom and yields (path, packaging)."""
    pom = read_pom(module_dir)
    packaging = pom.findtext("m:packaging", default="jar", namespaces=POM_NS)
    yield module_dir, packaging
    for module in pom.findall("m:modules/m:module", POM_NS):
        child = os.path.normpath(os.path.join(module_dir, module.text.strip()))
        yield from reactor_modules(child)


def shard_of(module):
    for path, shard in SPLIT.items():
        if module == path or module.startswith(path + "/"):
            return shard
    directory = module.split("/", 1)[0]
    return MERGED.get(directory, directory)


def layer_rank(shard):
    return (LAYERS.index(shard), "") if shard in LAYERS else (len(LAYERS), shard)


def selected_modules(impacted_file):
    testable = [path for path, packaging in reactor_modules() if packaging != "pom"]
    if impacted_file is None or not os.path.exists(impacted_file):
        return testable
    with open(impacted_file, encoding="utf-8") as lines:
        impacted = {os.path.normpath(line.strip()) for line in lines if line.strip()}
    return [module for module in testable if module in impacted]


def validate_windows_tiers(testable):
    testable_set = set(testable)
    for path in list(WINDOWS_EXCLUDED) + list(WINDOWS_UNIT_ONLY):
        if path not in testable_set:
            raise ValueError(f"unknown Windows tier module: {path}")
    overlap = set(WINDOWS_EXCLUDED) & set(WINDOWS_UNIT_ONLY)
    if overlap:
        raise ValueError(f"module in both Windows tiers: {', '.join(sorted(overlap))}")


def windows_shards():
    testable = [path for path, packaging in reactor_modules() if packaging != "pom"]
    shards = {}
    for module in testable:
        if module in WINDOWS_EXCLUDED:
            continue
        shard = "unit-only" if module in WINDOWS_UNIT_ONLY else shard_of(module)
        shards.setdefault(shard, []).append(module)
    if not shards:
        raise ValueError("no modules selected for Windows")

    return [
        {
            "shard": shard,
            "modules": ",".join(sorted(shards[shard])),
            "maven_args": "-Dskip.integration.tests=true" if shard == "unit-only" else "",
        }
        for shard in sorted(shards, key=layer_rank)
    ]


def write_windows_summary():
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary:
        return
    lines = ["## Windows module tiers", ""]
    for title, tiers in (
        ("Excluded from Windows testing", WINDOWS_EXCLUDED),
        ("Unit tests only on Windows", WINDOWS_UNIT_ONLY),
    ):
        lines += [f"### {title}", "", "| Module | Reason |", "|---|---|"]
        lines += [f"| `{path}` | {reason} |" for path, reason in tiers.items()]
        lines.append("")
    with open(summary, "a", encoding="utf-8") as out:
        out.write("\n".join(lines) + "\n")


def shard_matrix(impacted_file):
    shards = {}
    for module in selected_modules(impacted_file):
        shards.setdefault(shard_of(module), []).append(module)

    return [
        {"shard": shard, "modules": ",".join(sorted(shards[shard]))}
        for shard in sorted(shards, key=layer_rank)
    ]


def launch_shards(pool, maven_args):
    """Runs one Maven build per shard at the same time, in one run group.

    With a pool, the builds select that on-demand pool and share its workers through a common secret.
    Without one, the coordinator gives the tests to the workers that are connected to it.
    """
    shards = shard_matrix(None)
    group = f"citrus-shards-{uuid.uuid4()}"
    env = dict(os.environ)
    selection = []
    if pool:
        env["CTD_SHARD_BUILD_SECRET"] = secrets.token_urlsafe(32)
        selection = [f"-Dcitrus.test.distribution.poolId={pool}"]

    def run_shard(entry):
        args = ["./mvnw", *maven_args, "-pl", entry["modules"],
                "-Dcitrus.test.distribution.enabled=true",
                *selection,
                f"-Dcitrus.test.distribution.runGroup={group}",
                f"-Dcitrus.test.distribution.projectName={entry['shard']}"]
        status = subprocess.run(args, env=env, check=False).returncode
        print(f"Shard {entry['shard']}: Maven {'failed' if status else 'succeeded'}", flush=True)
        return status

    with ThreadPoolExecutor(max_workers=max(1, len(shards))) as workers:
        statuses = list(workers.map(run_shard, shards))
    return int(any(statuses))


def main():
    if sys.argv[1:2] == ["--launch-managed"]:
        if len(sys.argv) < 3:
            sys.exit("Usage: test-shards.py --launch-managed POOL [MAVEN_ARGS...]")
        sys.exit(launch_shards(sys.argv[2], sys.argv[3:] or ["verify"]))
    if sys.argv[1:2] == ["--launch-connected"]:
        sys.exit(launch_shards(None, sys.argv[2:] or ["verify"]))

    args = sys.argv[1:]
    if "--windows" in args:
        if [arg for arg in args if arg != "--windows"]:
            print("--windows does not take an impacted-modules file", file=sys.stderr)
            sys.exit(2)
        testable = [path for path, packaging in reactor_modules() if packaging != "pom"]
        try:
            validate_windows_tiers(testable)
            include = windows_shards()
        except ValueError as error:
            print(error, file=sys.stderr)
            sys.exit(1)
        write_windows_summary()
        for entry in include:
            print(f"{entry['shard']}: {entry['modules']}", file=sys.stderr)
        print(json.dumps({"include": include}))
        return

    include = shard_matrix(args[0] if args else None)
    for entry in include:
        print(f"{entry['shard']}: {entry['modules']}", file=sys.stderr)
    print(json.dumps({"include": include}))


if __name__ == "__main__":
    main()
