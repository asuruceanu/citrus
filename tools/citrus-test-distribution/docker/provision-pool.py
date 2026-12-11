# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

"""Provision the local Compose pool before its worker replicas start."""

import fcntl
import base64
import json
import ssl
import os
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

POOL_NAME = "Local Docker"
# The coordinator matches partition requirements against both the pool and its workers.
POOL_CAPABILITIES = {
    "jdk": "21",
    "citrus.workspace.v1": "true",
    "citrus.workspace.jvm-layout.v1": "true",
    "citrus.workspace.jvm-options.v1": "true",
    "citrus.workspace.quarkus.v1": "true",
    "citrus-worker": "true",
    "docker": "true",
}
CREDENTIALS = Path("/registration/credentials")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def provision():
    base = os.environ["CITRUS_DIST_COORDINATOR_URL"].rstrip("/")
    parsed = urlsplit(base)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.query or parsed.fragment:
        raise SystemExit("The provisioner requires an HTTPS coordinator URL")
    opener = build_opener(NoRedirect(), HTTPSHandler(context=ssl.create_default_context(
        cafile=os.environ.get("CITRUS_DIST_CA_FILE"))))
    client_id = os.environ["CITRUS_DIST_PROVISIONER_CLIENT_ID"]
    secret = os.environ["CITRUS_DIST_PROVISIONER_CLIENT_SECRET"]
    if not client_id or not secret:
        raise SystemExit("Supply the pool provisioner client ID and secret")
    basic = base64.b64encode(f"{client_id}:{secret}".encode()).decode()
    exchange = Request(base + "/token", data=b"grant_type=client_credentials",
                       headers={"Authorization": "Basic " + basic, "Content-Type": "application/x-www-form-urlencoded"})
    with opener.open(exchange, timeout=30) as response:
        token = json.load(response)["access_token"]

    def api(path="", body=None, method=None):
        request = Request(base + "/api/v1/agent-pools" + path,
                          data=None if body is None else json.dumps(body).encode(),
                          headers={"Content-Type": "application/json", "Authorization": "Bearer " + token}, method=method)
        with opener.open(request, timeout=30) as response:
            return json.load(response)

    matches = [pool for pool in api() if pool["displayName"] == POOL_NAME]
    if len(matches) > 1:
        raise SystemExit("Multiple pools are named Local Docker. Give each pool a unique name.")
    if matches:
        pool_id = matches[0]["poolId"]
        existing = matches[0]["capabilities"]
        if not existing:
            api("/" + pool_id, {"displayName": POOL_NAME, "capabilities": POOL_CAPABILITIES}, method="PUT")
        elif "docker" not in existing:
            # Pools created before Docker tests existed: keep their capabilities and add docker.
            api("/" + pool_id, {"displayName": POOL_NAME, "capabilities": {**existing, "docker": POOL_CAPABILITIES["docker"]}},
                method="PUT")
    else:
        pool_id = api(body={"displayName": POOL_NAME, "capabilities": POOL_CAPABILITIES,
                            "generateRegistrationKey": False})["pool"]["poolId"]

    if CREDENTIALS.exists():
        saved = CREDENTIALS.read_text().splitlines()
        if len(saved) == 3 and saved[0] == pool_id and saved[2]:
            keys = api("/" + pool_id)["registrationKeys"]
            if any(key["keyId"] == saved[1] and not key.get("revokedAt") for key in keys):
                return

    key = api(f"/{pool_id}/keys", {"description": "Local Docker Compose workers"})
    temporary = CREDENTIALS.with_suffix(".tmp")
    os.umask(0o077)
    temporary.write_text(f"{pool_id}\n{key['metadata']['keyId']}\n{key['secretKey']}\n")
    os.chown(temporary, 10001, 10001)
    temporary.replace(CREDENTIALS)


if __name__ == "__main__":
    # All replicas share this volume. Serialize inspection, issuance and atomic file replacement.
    with CREDENTIALS.with_suffix(".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        provision()
