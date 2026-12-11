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

# Rootless test Docker of a hosted worker. Runs as the rootless user (UID 10003).
# dockerd lives in rootlesskit's own network namespace, so rootlesskit publishes
# TCP 2375 to this container; the worker's private network is the only way in.
set -eu
export HOME=/home/rootless XDG_RUNTIME_DIR=/home/rootless/run
mkdir -p "$XDG_RUNTIME_DIR" "$HOME/.local/share/docker"
exec rootlesskit --net=slirp4netns --mtu=1500 --disable-host-loopback --port-driver=builtin \
    --copy-up=/etc --copy-up=/run -p 0.0.0.0:2375:2375/tcp \
    dockerd --host="unix://$XDG_RUNTIME_DIR/docker.sock" --host=tcp://0.0.0.0:2375 --tls=false
