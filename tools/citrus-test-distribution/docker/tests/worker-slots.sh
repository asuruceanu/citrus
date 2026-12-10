#!/bin/bash
# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

# Run on Linux, with the same Bash and GNU env as the worker image.
set -euo pipefail
entrypoint=$(cd "$(dirname "$0")/.." && pwd)/worker-entrypoint.sh
root=$(mktemp -d)
cleanup() {
    if [[ -n ${supervisor:-} ]]; then
        kill -TERM "$supervisor" 2>/dev/null || true
        wait "$supervisor" || true
    fi
    rm -rf "$root"
}
trap cleanup EXIT
mkdir "$root/bin" "$root/work"
cd "$root/work"
export CITRUS_DIST_HOSTED_BOOTSTRAP="$root/bootstrap.json"
touch "$CITRUS_DIST_HOSTED_BOOTSTRAP"
unset CITRUS_DIST_WORKER_ID CITRUS_DIST_WORKER_MAX_SLOTS CITRUS_DIST_COMPOSE_WORKER CITRUS_DIST_WORKER_JAVA_OPTS
export PATH="$root/bin:$PATH"

# Stand in for the slot JVM. Each child writes a report in its own working
# directory and must finish its in-flight work before the launcher returns.
cat > "$root/bin/java" <<'JAVA'
#!/bin/bash
set -eu
[[ -r "$CITRUS_DIST_HOSTED_BOOTSTRAP" ]]
slot=primary
for arg in "$@"; do
    if [[ $arg = -Dcitrus.test.distribution.worker.overflowSlot=true ]]; then slot=overflow; fi
done
if [[ $slot = overflow ]]; then [[ ${!#} = "--cache-dir=$PWD/cache" ]]; fi
if [[ -n ${CITRUS_DIST_WORKER_JAVA_OPTS:-} ]]; then
    agent=false
    debugger=false
    for arg in "$@"; do
        case "$arg" in
            -javaagent:*)
                jar=${arg#-javaagent:}
                [[ -f ${jar%%=*} && ${jar#*=} = 'tag=x=y' ]]
                agent=true ;;
            -agentlib:jdwp=*) debugger=true ;;
        esac
    done
    [[ $agent = true ]]
    if [[ $slot = primary ]]; then [[ $debugger = true ]]; else [[ $debugger = false ]]; fi
fi
trap 'echo "$slot" > report; exit 0' TERM
echo "$slot" > ready
while [[ ! -f finish ]]; do sleep 0.05; done
if [[ "$slot" == primary && -n ${TEST_PARTITION:-} ]]; then
    "$TEST_REAPER" "$TEST_EXCHANGE" </dev/null >"$TEST_STATE/reaper.log" 2>&1 &
fi
echo "$slot" > report
JAVA
chmod +x "$root/bin/java"

check_slots() {
    local expected=$1
    bash "$entrypoint" &
    supervisor=$!
    for ((i=0; i<100; i++)); do
        if [[ -f ready && ( $expected = 1 || -f overflow-slot/ready ) ]]; then break; fi
        kill -0 "$supervisor"
        sleep 0.05
    done
    [[ $(cat ready) = primary ]]
    if [[ $expected = 2 ]]; then
        [[ $(cat overflow-slot/ready) = overflow ]]
    else
        [[ ! -e overflow-slot ]]
    fi
    kill -TERM "$supervisor"
    wait "$supervisor"
    unset supervisor
    [[ $(cat report) = primary ]]
    if [[ $expected = 2 ]]; then [[ $(cat overflow-slot/report) = overflow ]]; fi
    rm ready report
}
check_slots 1
export CITRUS_DIST_HOSTED_BOOTSTRAP=../bootstrap.json
export CITRUS_DIST_WORKER_MAX_SLOTS=2
touch probe.jar
export CITRUS_DIST_WORKER_JAVA_OPTS="-javaagent:probe.jar=tag=x=y -agentlib:jdwp=transport=dt_socket,server=y,address=5005"
check_slots 2

# A retired slot hands cleanup to the supervisor container while the sibling continues.
TEST_REAPER="$(dirname "$entrypoint")/hosted-partition-cleanup.sh"
export TEST_REAPER
export TEST_PARTITION=ctd-partition-cf7ca65c-6b68-4b3b-8d23-452ec1df2d07
export TEST_EXCHANGE="$root/$TEST_PARTITION"
export TEST_STATE="$root/cleanup"
mkdir "$TEST_EXCHANGE" "$TEST_STATE"
cat > "$root/bin/docker" <<'DOCKER'
#!/bin/bash
set -eu
[[ "$#" == 4 && "$1" == rm && "$2" == -fv && "$3" == -- ]]
case "$4" in
    "$TEST_PARTITION"|"$TEST_PARTITION-docker-registry"|"$TEST_PARTITION-docker") ;;
    *) exit 2 ;;
esac
echo "$4" >> "$TEST_STATE/removals"
if [[ "$4" == "$TEST_PARTITION-docker" && ! -f "$TEST_STATE/engine-recovered" ]]; then
    touch "$TEST_STATE/retry-needed"
    exit 1
fi
DOCKER
chmod +x "$root/bin/docker"
rm overflow-slot/ready overflow-slot/report
bash "$entrypoint" &
supervisor=$!
for ((i=0; i<100; i++)); do
    if [[ -f ready && -f overflow-slot/ready ]]; then break; fi
    sleep 0.05
done
[[ -f ready && -f overflow-slot/ready ]]
touch finish
for ((i=0; i<100; i++)); do [[ ! -f report ]] || break; sleep 0.05; done
[[ $(cat report) = primary ]]
for ((i=0; i<100; i++)); do [[ ! -f "$TEST_STATE/retry-needed" ]] || break; sleep 0.05; done
[[ -f "$TEST_STATE/retry-needed" && -d "$TEST_EXCHANGE" ]]
touch "$TEST_STATE/engine-recovered"
for ((i=0; i<200; i++)); do [[ -d "$TEST_EXCHANGE" ]] || break; sleep 0.05; done
[[ ! -e "$TEST_EXCHANGE" ]]
[[ $(grep -Fxc "$TEST_PARTITION" "$TEST_STATE/removals") == 1 ]]
[[ $(grep -Fxc "$TEST_PARTITION-docker-registry" "$TEST_STATE/removals") == 1 ]]
[[ $(grep -Fxc "$TEST_PARTITION-docker" "$TEST_STATE/removals") -ge 2 ]]
# The sibling must still be running when background removal succeeds, before its own release.
[[ ! -f overflow-slot/report ]]
touch overflow-slot/finish
wait "$supervisor"
unset supervisor
[[ $(cat overflow-slot/report) = overflow ]]
