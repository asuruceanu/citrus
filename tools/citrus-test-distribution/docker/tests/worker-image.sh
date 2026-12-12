#!/bin/bash
# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

# Checks the worker image's rootless test Docker setup. Run inside the image:
#   docker run --rm --entrypoint bash -v "$PWD/tools/citrus-test-distribution/docker/tests:/t:ro" <worker image> /t/worker-image.sh
set -euo pipefail

fail() { echo "worker-image: $*" >&2; exit 1; }

# The test executor (10002) is mapped into the rootless user namespace after the
# subordinate range, so the test Docker can traverse and remove its files. The
# order keeps 200000+ inside at 1-65536 and puts 10002 inside at 65537, never at 0.
expected=$'rootless:200000:65536\nrootless:10002:1'
for file in /etc/subuid /etc/subgid; do
    [[ $(cat "$file") == "$expected" ]] || fail "$file is not the approved mapping:"$'\n'"$(cat "$file")"
done

# The mapping above was verified against these engine versions: rootlesskit maps
# every /etc/subuid and /etc/subgid range of the user, in file order. Re-verify it
# before changing either version.
[[ $(dockerd --version) == 'Docker version 29.9.2, '* ]] || fail "unexpected dockerd: $(dockerd --version)"
[[ $(rootlesskit --version) == 'rootlesskit version 3.3.0' ]] || fail "unexpected $(rootlesskit --version)"

echo 'worker-image: all checks passed'
