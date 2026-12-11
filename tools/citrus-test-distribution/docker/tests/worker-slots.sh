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
# Every JVM appends its main class, or -jar for a slot, to this log.
export CTD_TEST_JAVA_LOG="$root/java.log"
export CTD_TEST_SANDBOX_START_EXIT=0
export CTD_TEST_SANDBOX_START_BLOCK=false
export CTD_TEST_PRIMARY_EXIT=0
export CTD_TEST_SLOTS_LOG="$root/slots.log"
export CTD_TEST_SLOTS_REPLY=2

# Stand in for the sandbox helper and the slot JVMs. Each slot writes a report in
# its own working directory and must finish its in-flight work before the launcher returns.
cat > "$root/bin/java" <<'JAVA'
#!/bin/bash
set -eu
[[ -r "$CITRUS_DIST_HOSTED_BOOTSTRAP" ]]
if [[ ${*: -3:2} = 'org.citrusframework.distribution.worker.HostedSandbox slots' ]]; then
    # Records how the launcher asked; the answer comes from the test. The real
    # rule is covered by HostedSandboxTest.slotsCommandPrintsOnlyTheAllowedSlots.
    echo "HostedSandbox $* JAVA_TOOL_OPTIONS=${JAVA_TOOL_OPTIONS:-}" >> "$CTD_TEST_SLOTS_LOG"
    printf '%s\n' "$CTD_TEST_SLOTS_REPLY"
    exit 0
fi
if [[ ${*: -2:1} = org.citrusframework.distribution.worker.HostedSandbox ]]; then
    classpath=false
    previous=
    for arg in "$@"; do
        case "$arg" in
            -agentlib:jdwp*|-Xrunjdwp*)
                echo "HostedSandbox got a debugger" >> "$CTD_TEST_JAVA_LOG"
                exit 1 ;;
        esac
        if [[ $previous = -cp && $arg = '/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*' ]]; then
            classpath=true
        fi
        previous=$arg
    done
    if [[ $classpath != true ]]; then
        echo "HostedSandbox without the worker classpath" >> "$CTD_TEST_JAVA_LOG"
        exit 1
    fi
    if [[ ${!#} = start ]]; then
        echo "HostedSandbox start" >> "$CTD_TEST_JAVA_LOG"
        if [[ $CTD_TEST_SANDBOX_START_BLOCK = true ]]; then
            echo $$ > sandbox-starting
            while :; do sleep 0.05; done
        fi
        exit "$CTD_TEST_SANDBOX_START_EXIT"
    fi
    # The launcher ignores a failed removal, so a slot that is still running is logged.
    for dir in . overflow-slot; do
        if [[ -f $dir/ready && ! -f $dir/report ]]; then
            echo "HostedSandbox remove while a slot runs" >> "$CTD_TEST_JAVA_LOG"
            exit 1
        fi
    done
    echo "HostedSandbox remove" >> "$CTD_TEST_JAVA_LOG"
    exit 0
fi
echo -jar >> "$CTD_TEST_JAVA_LOG"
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
            -agentlib:jdwp=*|-Xrunjdwp:*) debugger=true ;;
        esac
    done
    [[ $agent = true ]]
    if [[ $slot = primary ]]; then [[ $debugger = true ]]; else [[ $debugger = false ]]; fi
fi
trap 'echo "$slot" > report; exit 0' TERM
echo "$slot" > ready
if [[ $slot = primary && $CTD_TEST_PRIMARY_EXIT != 0 ]]; then
    while [[ ! -f overflow-slot/ready ]]; do sleep 0.05; done
    echo "$slot" > report
    exit "$CTD_TEST_PRIMARY_EXIT"
fi
while [[ ! -f finish ]]; do sleep 0.05; done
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
    check_log "$expected"
}
# The sandbox starts before every slot JVM and is removed after all of them exit.
check_log() {
    local slots=$1 expected=("HostedSandbox start")
    for ((i=0; i<slots; i++)); do expected+=(-jar); done
    expected+=("HostedSandbox remove")
    [[ $(cat "$CTD_TEST_JAVA_LOG") = "$(printf '%s\n' "${expected[@]}")" ]]
    rm "$CTD_TEST_JAVA_LOG"
}
check_slots 1
export CITRUS_DIST_HOSTED_BOOTSTRAP=../bootstrap.json
export CITRUS_DIST_WORKER_MAX_SLOTS=2
touch probe.jar
export CITRUS_DIST_WORKER_JAVA_OPTS="-javaagent:probe.jar=tag=x=y -agentlib:jdwp=transport=dt_socket,server=y,address=5005"
check_slots 2

# An idle hosted slot can be released before its sibling has reported.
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
# A second TERM hook would write the report before this release.
sleep 0.3
[[ ! -f overflow-slot/report ]]
touch overflow-slot/finish
wait "$supervisor"
unset supervisor
[[ $(cat overflow-slot/report) = overflow ]]
check_log 2

# A sandbox that cannot start keeps every slot from starting and is cleaned up.
rm finish report overflow-slot/finish overflow-slot/report overflow-slot/ready ready
export CTD_TEST_SANDBOX_START_EXIT=3
status=0
bash "$entrypoint" || status=$?
[[ $status = 3 ]]
[[ $(cat "$CTD_TEST_JAVA_LOG") = "$(printf '%s\n' "HostedSandbox start" "HostedSandbox remove")" ]]
[[ ! -e ready && ! -e overflow-slot/ready ]]
rm "$CTD_TEST_JAVA_LOG"
export CTD_TEST_SANDBOX_START_EXIT=0

# TERM while the sandbox starts stops the helper at once and still cleans up.
export CTD_TEST_SANDBOX_START_BLOCK=true
bash "$entrypoint" &
supervisor=$!
for ((i=0; i<100; i++)); do [[ ! -f sandbox-starting ]] || break; sleep 0.05; done
helper=$(cat sandbox-starting)
kill -TERM "$supervisor"
for ((i=0; i<40; i++)); do kill -0 "$supervisor" 2>/dev/null || break; sleep 0.05; done
if kill -0 "$supervisor" 2>/dev/null; then echo 'TERM was deferred while the sandbox started' >&2; exit 1; fi
status=0
wait "$supervisor" || status=$?
unset supervisor
[[ $status = 0 ]]
if kill -0 "$helper" 2>/dev/null; then echo 'The sandbox helper outlived the launcher' >&2; exit 1; fi
[[ $(cat "$CTD_TEST_JAVA_LOG") = "$(printf '%s\n' "HostedSandbox start" "HostedSandbox remove")" ]]
[[ ! -e ready && ! -e overflow-slot/ready ]]
rm "$CTD_TEST_JAVA_LOG" sandbox-starting
export CTD_TEST_SANDBOX_START_BLOCK=false

# A slot that fails keeps its exit status, stops its sibling and the sandbox is still removed.
# -Xrunjdwp is the older debugger form; the helper and the overflow slot must not get it either.
export CTD_TEST_PRIMARY_EXIT=7
export CITRUS_DIST_WORKER_JAVA_OPTS="-javaagent:probe.jar=tag=x=y -Xrunjdwp:transport=dt_socket,server=y,address=5005"
status=0
bash "$entrypoint" || status=$?
[[ $status = 7 ]]
[[ $(cat report) = primary && $(cat overflow-slot/report) = overflow ]]
check_log 2

# Two requested slots are checked against the bootstrap by a JVM that gets none
# of the worker's Java options, so nothing else can answer on its stdout.
[[ $(wc -l < "$CTD_TEST_SLOTS_LOG") -gt 0 ]]
if grep -v -x 'HostedSandbox -cp /opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/\* org.citrusframework.distribution.worker.HostedSandbox slots 2 JAVA_TOOL_OPTIONS=' "$CTD_TEST_SLOTS_LOG"; then
    echo 'The slots helper got Java options' >&2; exit 1
fi
rm "$CTD_TEST_SLOTS_LOG"

# Docker for tests runs one slot even when two are requested, and says why.
rm -r report ready overflow-slot
export CTD_TEST_PRIMARY_EXIT=0
unset CITRUS_DIST_WORKER_JAVA_OPTS
export JAVA_TOOL_OPTIONS=-javaagent:probe.jar
export CTD_TEST_SLOTS_REPLY=1
check_slots 1 2> slots.err
grep -q 'Docker for tests runs one partition per worker; starting 1 slot instead of CITRUS_DIST_WORKER_MAX_SLOTS=2' slots.err
grep -q 'JAVA_TOOL_OPTIONS=$' "$CTD_TEST_SLOTS_LOG"
rm slots.err "$CTD_TEST_SLOTS_LOG"
unset JAVA_TOOL_OPTIONS

# Anything but 1 or 2 from the helper stops the launcher before any slot starts.
for reply in '' 3 'agent banner' $'1\n2'; do
    export CTD_TEST_SLOTS_REPLY="$reply"
    status=0
    bash "$entrypoint" 2> slots.err || status=$?
    [[ $status = 2 ]]
    grep -q 'Could not read the slots allowed by the hosted worker bootstrap' slots.err
    [[ ! -e "$CTD_TEST_JAVA_LOG" && ! -e ready ]]
    rm slots.err
done
echo 'worker-slots: all cases passed'

