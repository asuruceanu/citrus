#!/usr/bin/env bash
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
#
# Builds the Test Distribution manual into the Web UI help page and opens it in the browser,
# served the same way the coordinator serves it (/dist-ui/help/index.html next to ../theme.css).
#
# Usage: tools/citrus-test-distribution-manual/preview-help.sh [--no-build] [--port <port>]
#   --no-build  serve the last build without running Maven
#   --port      HTTP port (default 8765, or $PORT)
#
# Press Ctrl+C to stop the server.

set -euo pipefail

module_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_dir="$(cd "$module_dir/../.." && pwd)"
resources_dir="$repo_dir/tools/citrus-test-distribution-ui/target/classes/META-INF/resources"
port="${PORT:-8765}"
build=true

while [ $# -gt 0 ]; do
  case "$1" in
    --no-build) build=false ;;
    --port) port="$2"; shift ;;
    -h|--help) sed -n '17,24p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

if [ "$build" = true ]; then
  echo "Building the manual and the help page..."
  (cd "$repo_dir" && ./mvnw -q process-resources \
    -pl tools/citrus-test-distribution-manual,tools/citrus-test-distribution-ui)
fi

if [ ! -f "$resources_dir/dist-ui/help/index.html" ]; then
  echo "No help page at $resources_dir/dist-ui/help/index.html; run without --no-build." >&2
  exit 1
fi

if command -v lsof >/dev/null 2>&1 && lsof -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "Port $port is already in use; pass --port <port> or stop the other server." >&2
  exit 1
fi

url="http://localhost:$port/dist-ui/help/index.html?m=1"

open_browser() {
  # Wait until the server answers, then open the page.
  for _ in $(seq 1 50); do
    if curl -fsS -o /dev/null "http://localhost:$port/dist-ui/help/index.html" 2>/dev/null; then break; fi
    sleep 0.1
  done
  if command -v open >/dev/null 2>&1; then open "$url"
  elif command -v xdg-open >/dev/null 2>&1; then xdg-open "$url" >/dev/null 2>&1
  else echo "Open $url in your browser."
  fi
}

echo "Serving $url (Ctrl+C to stop)"
open_browser &
# A static server that tells the browser not to cache, so a rebuild shows up on reload.
exec python3 - "$port" "$resources_dir" <<'PY'
import functools, http.server, sys

class NoCacheHandler(http.server.SimpleHTTPRequestHandler):
    def end_headers(self):
        self.send_header('Cache-Control', 'no-store')
        super().end_headers()

port, directory = int(sys.argv[1]), sys.argv[2]
handler = functools.partial(NoCacheHandler, directory=directory)
with http.server.ThreadingHTTPServer(('127.0.0.1', port), handler) as server:
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
PY
