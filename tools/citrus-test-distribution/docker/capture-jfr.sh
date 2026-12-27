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

set -euo pipefail

if [[ $# != 4 || ! ${2:-} =~ ^[1-9][0-9]*$ || ! ${3:-} =~ ^[1-9][0-9]{0,3}$ ]]; then
    echo "Usage: $0 CONTAINER JVM_PID SECONDS OUTPUT.jfr" >&2
    exit 2
fi

container=$1
pid=$2
seconds=$3
output=$4
if [[ $output != *.jfr || -e $output || -L $output ]]; then
    echo "Choose a new .jfr output path: $output" >&2
    exit 2
fi

local_file=$(mktemp "${output}.XXXXXX")
remote_dir=
cleanup() {
    if [[ -n $remote_dir ]]; then
        docker exec "$container" jcmd "$pid" JFR.stop "name=${remote_dir##*/}" >/dev/null 2>&1 || true
        docker exec "$container" rm -f -- "$remote_dir/recording.jfr" >/dev/null 2>&1 || true
        docker exec "$container" rmdir -- "$remote_dir" >/dev/null 2>&1 || true
    fi
    rm -f -- "$local_file"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

remote_dir=$(docker exec "$container" mktemp -d /tmp/citrus-jfr.XXXXXX)
recording="$remote_dir/recording.jfr"
docker exec "$container" jcmd "$pid" JFR.start "name=${remote_dir##*/}" settings=profile \
    "duration=${seconds}s" maxsize=128m dumponexit=true "filename=$recording"
# A short-lived partition JVM writes the recording on exit. Otherwise the duration stops it.
sleep "$((seconds + 1))"
docker exec "$container" jfr summary "$recording" >/dev/null
docker cp "$container:$recording" "$local_file"
chmod 600 "$local_file"
ln -- "$local_file" "$output"
printf 'Wrote %s\n' "$output"
