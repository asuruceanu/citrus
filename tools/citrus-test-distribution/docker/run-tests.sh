#!/bin/sh
#
# Copyright the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

set -eu

usage() {
    printf 'Usage: %s (-all | -module <artifactId-or-module-path> | -shards [<pool-id>]) [-name <session-display-name>] [-- <Maven options>...]\n' "${0##*/}"
}

usage_error() {
    usage >&2
    exit 2
}

mode=
selector=
shard_pool=
session_name=
while [ "$#" -gt 0 ]; do
    case "$1" in
        --) shift; break ;;
        -h|--help)
            usage
            exit 0
            ;;
        -shards)
            [ -z "$mode" ] || usage_error
            mode=$1
            # Without a pool ID the shards use the workers that are connected to the coordinator.
            if [ "$#" -gt 1 ]; then
                case "$2" in
                    '') usage_error ;;
                    -*) ;;
                    *) shift; shard_pool=$1 ;;
                esac
            fi
            ;;
        -all|-module)
            [ -z "$mode" ] || usage_error
            mode=$1
            if [ "$mode" = -module ]; then
                shift
                case "${1:-}" in
                    ''|-*|!*|*,*) usage_error ;;
                    *[/:]*) selector=$1 ;;
                    *) selector=:$1 ;;
                esac
            fi
            ;;
        -name)
            [ -z "$session_name" ] || usage_error
            shift
            case "${1:-}" in
                -*) usage_error ;;
                *[![:space:]]*) session_name=$1 ;;
                *) usage_error ;;
            esac
            ;;
        *) usage_error ;;
    esac
    shift
done
[ -n "$mode" ] || usage_error
[ "$mode" != -shards ] || [ -z "$session_name" ] || usage_error

# This script decides pass or fail from the XML test reports, because Maven is told to ignore test failures.
# Options that turn those reports off would make a failing run look successful, so refuse them up front.
for maven_option in "$@"; do
    case "$maven_option" in
        -DdisableXmlReport|-DdisableXmlReport=true)
            printf '%s\n' "Maven option $maven_option turns off the XML test reports that this script uses to detect failures." >&2
            exit 1
            ;;
    esac
done

script_dir=$(CDPATH= cd "$(dirname "$0")" && pwd -P)
cd "$script_dir"
project_name=${COMPOSE_PROJECT_NAME:-citrus-test-distribution}
coordinator_url=${CITRUS_DIST_COORDINATOR_URL:-}
if [ -z "$coordinator_url" ]; then
    if ! address=$(docker compose --project-name "$project_name" --file "$script_dir/compose.yaml" \
        port coordinator 8765) || [ -z "$address" ]; then
        printf 'The Compose coordinator has no published address. Run %s/start.sh first.\n' "$script_dir" >&2
        exit 1
    fi
    coordinator_url="https://$address"
fi

repo_dir=$(CDPATH= cd "$script_dir/../../.." && pwd -P)
cd "$repo_dir"
local_repo="$repo_dir/target/citrus-distribution/maven-repository"
host_repo="$HOME/.m2/repository"

maven() {
    maven_base=$1
    shift
    MAVEN_BASEDIR="$maven_base" ./mvnw -B -ntp \
        "-Dmaven.repo.local=$local_repo" "$@"
}

version=$(maven "$repo_dir" -q -N help:evaluate -Dexpression=project.version -DforceStdout -Dstyle.color=never)
case "$version" in
    ''|*[!a-zA-Z0-9._+-]*)
        printf '%s\n' 'Could not determine the Citrus Maven project version.' >&2
        exit 1
        ;;
esac

extension_id=citrus-test-distribution-maven-extension
if [ "$mode" = -shards ]; then
    # Each independent -pl reactor needs all of its upstream artifacts installed.
    "$script_dir/bootstrap-maven-extension.sh" "$local_repo" --all
    # The shards also read the host's Maven cache, so they download only what the host does not have. Modules load the
    # Mockito agent by its path in the checkout's repository, so that one has to be there.
    maven "$repo_dir" -q -N dependency:copy-dependencies "-Dmaven.repo.local.tail=$host_repo" \
        -DincludeGroupIds=org.mockito -DincludeArtifactIds=mockito-core -Dmdep.useRepositoryLayout=true \
        "-DoutputDirectory=$local_repo" -Dcitrus.test.distribution.enabled=false
else
    "$script_dir/bootstrap-maven-extension.sh" "$local_repo" "$selector"
fi

# Use an invocation-specific descriptor so the checkout's Maven config stays untouched.
settings_dir=$(mktemp -d "${TMPDIR:-/tmp}/citrus-dist-maven.XXXXXX")
trap 'rm -r "$settings_dir"' 0
trap 'exit 130' INT
trap 'exit 143' TERM
cp -R .mvn "$settings_dir/.mvn"
# The build looks for the Citrus JBang script below Maven's base directory, which is this temporary one.
mkdir -p "$settings_dir/tools/jbang"
ln -s "$repo_dir/tools/jbang/dist" "$settings_dir/tools/jbang/dist"
awk -v version="$version" -v artifact="$extension_id" '
    index($0, "<artifactId>" artifact "</artifactId>") { found = 1 }
    /<\/extensions>[[:space:]]*$/ && !found {
        print "  <extension>"
        print "    <groupId>org.citrusframework.mvn</groupId>"
        print "    <artifactId>" artifact "</artifactId>"
        print "    <version>" version "</version>"
        print "  </extension>"
    }
    { print }
' .mvn/extensions.xml > "$settings_dir/.mvn/extensions.xml"

# Test failures do not stop Maven, so a failing unit test no longer skips its module's integration tests.
# The test reports written during this run decide whether a test failed. A crashed test JVM still fails Maven.
run_started="$settings_dir/run-started"
: > "$run_started"
failed_test_reports() {
    # Write the list to a file so that errors from find are not hidden inside a pipe.
    report_list="$settings_dir/test-reports.list"
    find "$repo_dir" -name node_modules -prune -o -type f \( -path '*/target/surefire-reports/TEST-*.xml' \
        -o -path '*/target/failsafe-reports/TEST-*.xml' \) -newer "$run_started" -print > "$report_list" || return 2
    while IFS= read -r report; do
        if grep -qE '<testsuite [^>]*(failures|errors)="[1-9]' "$report"; then
            printf '%s\n' "$report"
        elif [ "$?" -ne 1 ]; then
            return 2  # grep status 1 means "no failures"; any other status is a read error
        fi
    done < "$report_list"
    return 0
}
report_test_failures() {
    if ! failed=$(failed_test_reports); then
        printf '%s\n' 'Could not read the test reports, so the test result is unknown.' >&2
        return 1
    fi
    if [ -n "$failed" ]; then
        printf '%s\n' 'Tests failed. See these reports:' "$failed" >&2
        return 1
    fi
}

if [ "$mode" = -shards ]; then
    status=0
    # All classes were compiled a moment ago, so compile only what is out of date.
    # Test classes that usually take less than two seconds run on this machine, which leaves the workers to longer ones.
    # Six builds at once can keep the coordinator busy for longer than the default three seconds, so wait longer for it.
    # Options given by the user come last, so that they override these defaults.
    set -- -B -ntp --fail-at-end verify "-Dmaven.repo.local=$local_repo" "-Dmaven.repo.local.tail=$host_repo" \
        -Dmaven.compiler.useIncrementalCompilation=false -Dmaven.source.skip=true -Dmaven.javadoc.skip=true \
        -Dmaven.test.failure.ignore=true \
        "-Dcitrus.test.distribution.coordinatorUrl=$coordinator_url" -Dcitrus.test.distribution.fallbackLocal=false \
        -Dcitrus.test.distribution.minRemoteDurationMs=2000 -Dcitrus.test.distribution.minRemoteColdUnits=0 \
        -Dcitrus.test.distribution.connectTimeoutMs=15000 -Dcitrus.test.distribution.backgroundTests=true "$@"
    if [ -n "$shard_pool" ]; then
        set -- --launch-managed "$shard_pool" "$@"
    else
        set -- --launch-connected "$@"
    fi
    # JBang takes the Citrus modules of this checkout from the repository that they were just installed to.
    JBANG_REPO="$local_repo" MAVEN_BASEDIR="$settings_dir" python3 .github/scripts/test-shards.py "$@" || status=$?
    report_test_failures || exit 1
    exit $status
fi

if [ -n "$selector" ]; then
    set -- -pl "$selector" "$@"
fi

if [ -n "$session_name" ]; then
    set -- "$@" "-Dcitrus.test.distribution.projectName=$session_name"
fi

# Background tests need --fail-at-end. Options given by the user come last, so that they override these defaults.
# Preserve both the live console output and the reactor outcome.
verify_log="$settings_dir/verify.log"
{ maven "$settings_dir" --fail-at-end -Dstyle.color=never verify -Dmaven.source.skip=true -Dmaven.javadoc.skip=true \
    -Dmaven.test.failure.ignore=true \
    -Dcitrus.test.distribution.enabled=true \
    "-Dcitrus.test.distribution.coordinatorUrl=$coordinator_url" \
    -Dcitrus.test.distribution.fallbackLocal=false \
    -Dcitrus.test.distribution.minRemoteDurationMs=0 \
    -Dcitrus.test.distribution.minRemoteColdUnits=0 \
    -Dcitrus.test.distribution.backgroundTests=true "$@" || echo failed > "$settings_dir/maven-failed"; } | tee "$verify_log"
report_test_failures || exit 1
if [ -f "$settings_dir/maven-failed" ] || grep -Fqx '[INFO] Build failures were ignored.' "$verify_log" ||
    grep -Fqx '[INFO] BUILD FAILURE' "$verify_log" || ! grep -Fqx '[INFO] BUILD SUCCESS' "$verify_log"; then
    exit 1
fi
