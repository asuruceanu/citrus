#!/bin/bash
# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

# The trusted supervisor launches one reaper per retired slot. It can exit as soon as Docker
# confirms removal, or the ephemeral runner can reclaim all remaining resources on job teardown.
set -eu
exchange=${1:?expected private partition exchange directory}
partition=${exchange##*/}
[[ "$partition" =~ ^ctd-partition-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$ ]]
[[ "$exchange" == /* ]]
pending=("$partition" "$partition-docker-registry" "$partition-docker")
delay=1
while (( ${#pending[@]} )); do
    remaining=()
    for container in "${pending[@]}"; do
        # --force accepts already removed containers, --volumes reclaims their anonymous data.
        if ! timeout --kill-after=1s 5s docker rm -fv -- "$container" >/dev/null 2>&1; then
            remaining+=("$container")
        fi
    done
    pending=("${remaining[@]}")
    if (( ${#pending[@]} )); then
        sleep "$delay"
        delay=$((delay < 16 ? delay * 2 : 30))
    fi
done
rm -rf -- "$exchange"
echo "Removed retired partition $partition and its exchange"
