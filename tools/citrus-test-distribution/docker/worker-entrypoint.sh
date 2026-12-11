#!/bin/bash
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

if [ "${CITRUS_DIST_COMPOSE_WORKER:-}" = true ]; then
    {
        read -r CITRUS_DIST_WORKER_POOL || true
        read -r CITRUS_DIST_WORKER_REGISTRATION_KEY_ID || true
        read -r CITRUS_DIST_WORKER_REGISTRATION_KEY || true
    } < /registration/credentials
    : "${CITRUS_DIST_WORKER_POOL:?Missing CITRUS_DIST_WORKER_POOL}"
    : "${CITRUS_DIST_WORKER_REGISTRATION_KEY_ID:?Missing CITRUS_DIST_WORKER_REGISTRATION_KEY_ID}"
    : "${CITRUS_DIST_WORKER_REGISTRATION_KEY:?Missing CITRUS_DIST_WORKER_REGISTRATION_KEY}"
    export CITRUS_DIST_WORKER_POOL CITRUS_DIST_WORKER_REGISTRATION_KEY_ID CITRUS_DIST_WORKER_REGISTRATION_KEY
    # Docker DNS registers the Compose replica name even when the container is recreated.
    ip=$(hostname -i | awk '{print $1}')
    replica=$(getent -s dns hosts "$ip" | sed -n 's/^[^ ]*[[:space:]]*[^ ]*-worker-\([0-9][0-9]*\)\..*/\1/p' | head -1)
    if [ -z "$replica" ]; then
        echo "Could not resolve the Compose worker replica name for $ip" >&2
        exit 1
    fi
    export CITRUS_DIST_WORKER_ID="worker-$replica"
fi

if [ -n "${CITRUS_DIST_HOSTED_BOOTSTRAP:-}" ]; then
    if [[ "$CITRUS_DIST_HOSTED_BOOTSTRAP" != /* ]]; then
        export CITRUS_DIST_HOSTED_BOOTSTRAP="$PWD/$CITRUS_DIST_HOSTED_BOOTSTRAP"
    fi
    [[ -f "$CITRUS_DIST_HOSTED_BOOTSTRAP" && -r "$CITRUS_DIST_HOSTED_BOOTSTRAP" ]] || {
        echo 'Hosted supervisor requires a readable bootstrap file' >&2
        exit 2
    }
fi

read -r -a java_opts <<< "${CITRUS_DIST_WORKER_JAVA_OPTS:-}"
if [ -n "${CITRUS_DIST_CA_FILE:-}" ]; then
    trust_dir=$(mktemp -d)
    chmod 700 "$trust_dir"
    keytool -importcert -noprompt -alias coordinator -file "$CITRUS_DIST_CA_FILE" \
        -keystore "$trust_dir/trust.p12" -storetype PKCS12 -storepass changeit
    java_opts+=("-Djavax.net.ssl.trustStore=$trust_dir/trust.p12" "-Djavax.net.ssl.trustStorePassword=changeit")
fi
worker_command=("-Dcitrus.test.distribution.worker.handshakeTimeoutMs=${CITRUS_DIST_WORKER_HANDSHAKE_TIMEOUT_MS:-90000}" -jar /opt/citrus/worker/citrus-test-distribution-worker.jar)
# Independent workers learn their pool policy from the primary registration.
# Keep the packaged overflow directory so existing journals survive a restart.
if [[ -z "${CITRUS_DIST_HOSTED_BOOTSTRAP:-}" ]]; then
    export CITRUS_DIST_WORKER_OVERFLOW_DIR="$PWD/overflow-slot"
    exec java "${java_opts[@]}" "${worker_command[@]}" "$@"
fi
slots=${CITRUS_DIST_WORKER_MAX_SLOTS:-1}
case "$slots" in
    1|2) ;;
    *) echo 'CITRUS_DIST_WORKER_MAX_SLOTS must be 1 or 2' >&2; exit 2 ;;
esac

# The supervisor's private network and test Docker exist while any slot runs.
# A debugger agent would suspend the helper JVM, so the helper never gets one.
sandbox_opts=()
for opt in "${java_opts[@]}"; do
    case "$opt" in
        -agentlib:jdwp|-agentlib:jdwp=*|-Xrunjdwp:*) ;;
        *) sandbox_opts+=("$opt") ;;
    esac
done
sandbox=(java "${sandbox_opts[@]}" -cp '/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*'
    org.citrusframework.distribution.worker.HostedSandbox)

# The test Docker is cleaned after every partition, which would remove what a
# second slot's partition is using. Docker for tests therefore runs one slot.
# Its answer is read from stdout, so this JVM gets none of the worker's Java
# options: an agent could print there too.
if [[ "$slots" == 2 ]]; then
    allowed=$(env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS java \
        -cp '/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*' \
        org.citrusframework.distribution.worker.HostedSandbox slots "$slots") || exit 2
    case "$allowed" in
        1|2) ;;
        *) echo 'Could not read the slots allowed by the hosted worker bootstrap' >&2; exit 2 ;;
    esac
    if [[ "$allowed" != "$slots" ]]; then
        echo "Docker for tests runs one partition per worker; starting 1 slot instead of CITRUS_DIST_WORKER_MAX_SLOTS=$slots" >&2
        slots=$allowed
    fi
fi

# Each slot has its own JVM, working directory, cache lock and durable result journal.
# Hosted supervisors derive the shared worker ID from the reservation in the bootstrap.
overflow_dir="$PWD/overflow-slot"
children=()
stop_slots() {
    trap - TERM INT
    kill -TERM "${children[@]}" 2>/dev/null || true
    wait || true
}
trap 'stop_slots; "${sandbox[@]}" remove || true; exit 0' TERM INT
# Bash runs a trap only after a foreground command returns. The helper JVM runs as
# a child, so TERM or INT stops it at once and the trap still removes the sandbox.
"${sandbox[@]}" start &
children+=("$!")
started=0
wait "${children[0]}" || started=$?
children=()
if [[ "$started" != 0 ]]; then
    "${sandbox[@]}" remove || true
    exit 3
fi
# Bash ignores SIGINT in background jobs. Reset it so their test JVMs can handle it.
env --default-signal=INT java "${java_opts[@]}" "${worker_command[@]}" "$@" &
children+=("$!")
if [[ "$slots" == 2 ]]; then
    mkdir -p "$overflow_dir"
    (
        overflow_opts=()
        for opt in "${java_opts[@]}"; do
            case "$opt" in
                -agentlib:jdwp|-agentlib:jdwp=*|-Xrunjdwp:*) continue ;;
                -javaagent:/*) ;;
                -javaagent:*) opt="-javaagent:$PWD/${opt#-javaagent:}" ;;
            esac
            overflow_opts+=("$opt")
        done
        cd "$overflow_dir"
        exec env --default-signal=INT java "${overflow_opts[@]}" -Dcitrus.test.distribution.worker.overflowSlot=true "${worker_command[@]}" "$@" --cache-dir="$overflow_dir/cache"
    ) &
    children+=("$!")
fi
status=0
wait -n || status=$?
if [[ "$status" == 0 ]]; then
    # The coordinator may release an idle slot while its sibling is still
    # running a partition. Each hosted slot receives its own drain request.
    for child in "${children[@]}"; do
        wait "$child" || status=$?
    done
else
    stop_slots
fi
"${sandbox[@]}" remove || true
exit "$status"
