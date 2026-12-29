#!/bin/zsh
# Run all CI shards from incubator/test-distribution on pool j30krvq1 from macOS.
# Use --list-modules to preview the selection without submitting a build.
# Tests of several modules run in the background. CTD_BACKGROUND_TESTS_MAX sets how many per shard; 0 switches this off.
set -eu
set -o pipefail
run_root=${TMPDIR:-/private/tmp}
branch=incubator/test-distribution
background_args=(-Dcitrus.test.distribution.backgroundTests=true)
if [[ -n ${CTD_BACKGROUND_TESTS_MAX:-} ]]; then
  if [[ ! $CTD_BACKGROUND_TESTS_MAX =~ '^(0|[1-9][0-9]*)$' ]]; then
    print -u2 "CTD_BACKGROUND_TESTS_MAX must be a whole number, 0 or higher"
    exit 2
  fi
  if [[ $CTD_BACKGROUND_TESTS_MAX == 0 ]]; then
    background_args=(-Dcitrus.test.distribution.backgroundTests=false)
  else
    background_args+=("-Dcitrus.test.distribution.backgroundTests.max=$CTD_BACKGROUND_TESTS_MAX")
  fi
fi
case ${1:-} in
  --list-modules)
    run_dir=$(mktemp -d "$run_root/ctd-list.XXXXXXXX")
    trap 'rm -rf -- "$run_dir"' EXIT ;;
  '')
    run_dir=$(mktemp -d "$run_root/shards-$(date -u +%Y%m%dT%H%M%SZ).XXXXXXXX")
    print "Run logs: $run_dir" ;;
  *) print -u2 "Usage: ${0:t} [--list-modules]"; exit 2 ;;
esac
source_dir="$run_dir/source"
git clone --quiet --depth 1 --single-branch --branch "$branch" https://github.com/asuruceanu/citrus.git "$source_dir"
cd "$source_dir"
revision=$(git rev-parse HEAD)
print -u2 "Citrus source: $branch @ $revision"
print -r -- "$revision" > "$run_dir/revision"
matrix=$(python3 -I .github/scripts/test-shards.py | python3 -c '
import json, sys
seen = set()
for entry in json.load(sys.stdin)["include"]:
    shard, projects = entry["shard"], entry["modules"]
    if not shard.isidentifier() or not projects:
        sys.exit("Invalid shard entry")
    for project in projects.split(","):
        if not project or project in seen:
            sys.exit("Invalid or duplicate project: " + project)
        seen.add(project)
    print(shard, projects, sep="|")
if not seen:
    sys.exit("Empty shard matrix")
')
if [[ ${1:-} == --list-modules ]]; then
  print -r -- "$matrix" | cut -d '|' -f 2 | tr ',' '\n'
  exit 0
fi
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export PATH="$JAVA_HOME/bin:$PATH"
export MAVEN_OPTS="${MAVEN_OPTS:+$MAVEN_OPTS }-Dorg.slf4j.simpleLogger.showDateTime=true"
export CITRUS_DIST_COORDINATOR_URL=https://78.232.44.40
export CITRUS_DIST_CI_CLIENT_ID=1eabe7c2-b4d4-4137-81ed-fdbddbd1d278
read -rs 'CITRUS_DIST_CI_CLIENT_SECRET?Citrus launcher client secret (hidden): '
echo
[[ -n "$CITRUS_DIST_CI_CLIENT_SECRET" ]] || { echo 'A launcher client secret is required.'; exit 1; }
export CITRUS_DIST_CI_CLIENT_SECRET
run_group="citrus-full-${run_dir:t}-LPT"
print "Run group: $run_group"
base_args=(-B -ntp "-Dmaven.repo.local.tail=$HOME/.m2/repository" -Dmaven.javadoc.skip=true -Dmaven.source.skip=true)
print "Installing the reactor and CTD Maven extension from $revision (prepare.log)"
if ! (
  sh tools/citrus-test-distribution/docker/bootstrap-maven-extension.sh "$run_dir/repository" --all &&
    # Surefire and Failsafe load the agent by file path in each shard's primary repository.
    ./mvnw "${base_args[@]}" "-Dmaven.repo.local=$run_dir/repository" -N dependency:copy-dependencies \
      -DincludeGroupIds=org.mockito -DincludeArtifactIds=mockito-core -Dmdep.useRepositoryLayout=true \
      "-DoutputDirectory=$run_dir/repository" -Dcitrus.test.distribution.enabled=false
) > "$run_dir/prepare.log" 2>&1; then
  tail -40 "$run_dir/prepare.log"
  exit 1
fi
# Use the version actually installed into this run's fresh repository.
extension=citrus-test-distribution-maven-extension
installed_poms=("$run_dir/repository/org/citrusframework/mvn/$extension"/*/"$extension"-*.pom(N))
if (( ${#installed_poms} != 1 )); then
  print -u2 "Could not identify the freshly installed CTD Maven extension."
  exit 1
fi
version_dir=${installed_poms[1]:h}
extension_version=${version_dir:t}
[[ -s "$version_dir/$extension-$extension_version.jar" ]] || { print -u2 "Missing CTD extension JAR"; exit 1; }
python3 - "$extension" "$extension_version" "$run_dir/extensions.xml" <<'PYXML'
import sys
import xml.etree.ElementTree as ET

artifact, version, output = sys.argv[1:]
root = ET.parse(".mvn/extensions.xml").getroot()
ns = root.tag[:-len("extensions")]
for ext in root.findall(ns + "extension"):
    if (ext.findtext(ns + "groupId"), ext.findtext(ns + "artifactId")) == ("org.citrusframework.mvn", artifact):
        break
else:
    ext = ET.SubElement(root, ns + "extension")
    ET.SubElement(ext, ns + "groupId").text = "org.citrusframework.mvn"
    ET.SubElement(ext, ns + "artifactId").text = artifact
node = ext.find(ns + "version")
if node is None:
    node = ET.SubElement(ext, ns + "version")
node.text = version
if ns:
    ET.register_namespace("", ns[1:-1])
ET.ElementTree(root).write(output, encoding="utf-8", xml_declaration=True)
PYXML
CTD_SHARD_BUILD_SECRET=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
export CTD_SHARD_BUILD_SECRET

run_shard() (
  set -e
  local shard=$1 projects=$2 work="$run_dir/$1" maven_status=0 report_status=0
  mkdir -p "$work"
  git clone --quiet --local "$source_dir" "$work/source"
  cp "$run_dir/extensions.xml" "$work/source/.mvn/extensions.xml"
  cp -cR "$run_dir/repository" "$work/m2"
  cd "$work/source"
  export CITRUS_JBANG_APP="$PWD/tools/jbang/src/main/java/main/CitrusJBang.java"
  local run_marker="$work/start"
  touch "$run_marker"
  local -a profile
  profile=()
  if [[ ",$projects," == *,connectors/citrus-playwright,* ]]; then
    profile=(-Pplaywright-runtimes)
  fi
  ./mvnw "${base_args[@]}" "-Dmaven.repo.local=$work/m2" --fail-at-end -Dmaven.test.failure.ignore=true \
    -pl "$projects" "${profile[@]}" "${background_args[@]}" -Dcitrus.test.distribution.enabled=true \
    -Dcitrus.test.distribution.partitionPolicy=LPT -Dcitrus.test.distribution.poolId=j30krvq1 \
    "-Dcitrus.test.distribution.projectName=$shard" -Dcitrus.test.distribution.minRemoteDurationMs=5000 \
    "-Dcitrus.test.distribution.runGroup=$run_group" verify || maven_status=$?
python3 - "$run_marker" "$projects" <<'PYREPORT' || report_status=$?
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

started = Path(sys.argv[1]).stat().st_mtime_ns
failed = False
for module in sys.argv[2].split(","):
    for directory in ("surefire-reports", "failsafe-reports"):
        reports = Path(module, "target", directory)
        for path in sorted(reports.glob("TEST-*.xml")):
            if path.stat().st_mtime_ns < started:
                continue
            suite = ET.parse(path).getroot()
            failures = int(suite.get("failures", 0))
            errors = int(suite.get("errors", 0))
            if failures or errors:
                print(f"{module} / {suite.get('name', path.stem)}: {failures} failures, {errors} errors")
                failed = True
sys.exit(int(failed))
PYREPORT
  (( maven_status == 0 )) || exit "$maven_status"
  exit "$report_status"
)

typeset -a shard_names shard_pids
for row in "${(@f)matrix}"; do
  name=${row%%|*}
  print "Starting $name ($run_dir/$name.log)"
  run_shard "$name" "${row#*|}" > "$run_dir/$name.log" 2>&1 &
  shard_names+=("$name")
  shard_pids+=("$!")
done
overall=0
for (( i=1; i<=${#shard_pids}; i++ )); do
  if wait "${shard_pids[i]}"; then
    print "PASS ${shard_names[i]}"
  else
    print "FAIL ${shard_names[i]} — see $run_dir/${shard_names[i]}.log"
    overall=1
  fi
done
exit "$overall"
