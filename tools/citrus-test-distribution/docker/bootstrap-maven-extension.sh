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

# Install the submitting checkout's extension and its protocol into the repository
# that Maven will use at startup. Shards can copy this repository after install.
if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
    echo "Usage: ${0##*/} <local-repository> [additional-reactor-projects | --all]" >&2
    exit 2
fi
mkdir -p "$1"
local_repo=$(CDPATH= cd "$1" && pwd -P)
repo_dir=$(CDPATH= cd "$(dirname "$0")/../../.." && pwd -P)
projects=:citrus-test-distribution-maven-extension
case "${2:-}" in
    # One module at a time: the schema generator of several modules can fail with "Stream closed" in a parallel build.
    --all) set -- ;;
    '') set -- -pl "$projects" -am ;;
    *) set -- -pl "$projects,$2" -am ;;
esac
cd "$repo_dir"
MAVEN_BASEDIR="$repo_dir" exec ./mvnw -B -ntp "-Dmaven.repo.local=$local_repo" \
    "-Dmaven.repo.local.tail=$HOME/.m2/repository" "$@" install \
    -DskipTests -Dmaven.source.skip=true -Dmaven.javadoc.skip=true -Dcitrus.test.distribution.enabled=false
