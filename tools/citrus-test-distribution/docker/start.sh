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

rancher=false
case "$#:${1:-}" in
    0:) ;;
    1:--rancher) rancher=true ;;
    *) printf 'Usage: %s [--rancher]\n' "${0##*/}" >&2; exit 2 ;;
esac

script_dir=$(CDPATH= cd "$(dirname "$0")" && pwd -P)
cd "$script_dir"
project_name=${COMPOSE_PROJECT_NAME:-citrus-test-distribution}

compose() {
    if "$rancher"; then
        docker compose --project-name "$project_name" -f "$script_dir/compose.yaml" -f "$script_dir/compose.rancher.yaml" "$@"
    else
        docker compose --project-name "$project_name" -f "$script_dir/compose.yaml" "$@"
    fi
}

if "$rancher"; then
    if [ -z "${CITRUS_DIST_PUBLIC_ORIGIN:-}" ]; then
        public_port=${CTD_HTTPS_PORT:-443}
        public_port=${public_port##*:}
        case "$public_port" in
            443|0) ;;
            *) export CITRUS_DIST_PUBLIC_ORIGIN="https://${CTD_PUBLIC_HOST:-ctd.citrus.org}:$public_port" ;;
        esac
    fi
    compose stop caddy
    compose --profile independent-workers stop worker pool-init
    compose up --detach --build --wait postgres coordinator
    compose up --detach --no-deps --force-recreate local-admin
    compose wait local-admin
    compose exec -T coordinator curl --fail --silent --cacert /tls/ca.pem https://coordinator:8765/internal/setup-ready
    compose up --detach --no-deps caddy
    public_origin="https://${CTD_PUBLIC_HOST:-ctd.citrus.org}"
    case "${CTD_HTTPS_PORT:-443}" in
        443) ;;
        *:*) port=$(compose port caddy 443); public_origin="$public_origin:${port##*:}" ;;
        *) public_origin="$public_origin:$CTD_HTTPS_PORT" ;;
    esac
    printf 'Citrus dashboard: %s/ui/index.html#overview\n' "$public_origin"
    exit 0
fi

# The socket belongs to the Docker engine host, which may be a Linux VM.
if [ -z "${CITRUS_DIST_DOCKER_GID:-}" ]; then
    engine_socket=${CITRUS_DIST_DOCKER_SOCKET:-/var/run/docker.sock}
    CITRUS_DIST_DOCKER_GID=$(docker run --rm \
        --mount "type=bind,source=$engine_socket,target=/engine.sock" \
        --entrypoint stat postgres:16-alpine -c %g /engine.sock)
    export CITRUS_DIST_DOCKER_GID
fi

compose up --detach --build --wait postgres coordinator
compose up --detach --no-deps local-admin
compose wait local-admin

if [ -n "${CITRUS_DIST_PROVISIONER_CLIENT_ID:-}" ] && [ -n "${CITRUS_DIST_PROVISIONER_CLIENT_SECRET:-}" ]; then
    compose up --detach --build --wait pool-init worker
else
    printf '%s\n' 'To start new workers, issue a Local Docker provisioner credential from Worker pools, export its client ID and secret, and run start.sh again.'
fi

coordinator_address=$(compose port coordinator 8765)
origin="https://$coordinator_address"
# A remembered browser session belongs to the hostname originally used to sign in.
configured_origin=$(compose exec -T coordinator printenv CITRUS_DIST_PUBLIC_ORIGIN)
if [ "$configured_origin" = "https://localhost:${coordinator_address##*:}" ]; then
    origin=$configured_origin
fi
dashboard_url="$origin/ui/index.html#overview"
printf 'Citrus dashboard: %s\n' "$dashboard_url"

case "$(uname -s)" in
    Darwin) launcher=open ;;
    Linux)
        [ -n "${DISPLAY:-}${WAYLAND_DISPLAY:-}" ] || exit 0
        launcher=xdg-open
        ;;
    *) exit 0 ;;
esac

umask 077
launch_dir=$(mktemp -d)
trap 'rm -rf "$launch_dir"' EXIT
compose cp local-admin:/state/login.json "$launch_dir/login.json"
if grep -qx null "$launch_dir/login.json"; then
    # An existing, manually onboarded account uses its normal browser session.
    "$launcher" "$dashboard_url"
    exit 0
fi

compose cp coordinator:/tls/ca.pem "$launch_dir/ca.pem"
compose cp coordinator:/tls/server.pem "$launch_dir/server.pem"
mkfifo "$launch_dir/ready"
NODE_EXTRA_CA_CERTS="$launch_dir/ca.pem" node "$script_dir/open-dashboard.mjs" "$origin" "$launch_dir/server.pem" \
    <"$launch_dir/login.json" >"$launch_dir/ready" &
dashboard_pid=$!
if IFS= read -r result <"$launch_dir/ready"; then
    printf '%s\n' "$result"
else
    wait "$dashboard_pid"
    exit 1
fi
