# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.
"""Verify the Rancher profile with an isolated Compose project, loopback ports and temporary CAs."""
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import ssl
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from authentication import create_tls, STACK


def verify(directory):
    cert, key, ca = create_tls(directory)
    project = "ctd-bootstrap-" + secrets.token_hex(5)
    stack = directory / "stack"
    stack.mkdir()
    for filename in ("compose.rancher.yaml", "start.sh", "local-admin.py", "provision-pool.py"):
        shutil.copy2(STACK / filename, stack / filename)
    # Exercise the real entrypoint with release images and the same two-file merge.
    base = (STACK / "compose.yaml").read_text()
    for target in ("coordinator", "worker"):
        build = "    build:\n      context: ../../..\n      dockerfile: tools/citrus-test-distribution/docker/Dockerfile\n      target: " + target + "\n"
        assert base.count(build) == 1
        image = os.environ.get("CTD_TEST_" + target.upper() + "_IMAGE", "ctd-" + target + "-checkpoint-local:verify")
        base = base.replace(build, "    image: " + image + "\n")
    (stack / "compose.yaml").write_text(base)
    caddyfile = stack / "Caddyfile"
    caddyfile.write_text("{\n local_certs\n}\n" + (STACK / "Caddyfile").read_text())
    env = {**os.environ, "COMPOSE_PROJECT_NAME": project, "CTD_PUBLIC_HOST": "localhost", "CTD_HTTP_PORT": "127.0.0.1:0", "CTD_HTTPS_PORT": "127.0.0.1:0",
           "CITRUS_DIST_SERVER_CERT_FILE": str(cert), "CITRUS_DIST_SERVER_KEY_FILE": str(key), "CITRUS_DIST_CA_FILE": str(ca),
           "CTD_GITHUB_CREDENTIAL_DIR": str(directory / "empty-catalogue"), "CITRUS_DIST_LOCAL_ADMIN_EMAIL": "admin@example.org",
           "CITRUS_DIST_LOCAL_ADMIN_PASSWORD": "Ct9!" + secrets.token_hex(24)}
    (directory / "empty-catalogue").mkdir()
    command = ["docker", "compose", "-p", project, "-f", str(stack / "compose.yaml"), "-f", str(stack / "compose.rancher.yaml")]

    def compose(*args, check=True, stdin=None):
        return subprocess.run([*command, *args], env=env, check=check, input=stdin, capture_output=True, timeout=180)

    try:
        services = json.loads(compose("config", "--format", "json").stdout)["services"]
        assert set(services) == {"caddy", "postgres", "coordinator", "local-admin"}
        assert [s for s in services if services[s].get("ports")] == ["caddy"]
        compose("up", "--no-build", "-d", "--wait", "postgres", "coordinator")
        invalid = subprocess.run([stack / "start.sh", "--rancher"], env={**env, "CITRUS_DIST_LOCAL_ADMIN_PASSWORD":"x"},
                                 capture_output=True, timeout=180)
        assert invalid.returncode != 0
        assert not compose("ps", "-q", "caddy").stdout.strip()
        compose("up", "-d", "--no-deps", "caddy")
        address = compose("port", "caddy", "443").stdout.decode().strip()
        base = "https://localhost:" + address.rsplit(":", 1)[1]
        trust = directory / "public.pem"
        for _ in range(100):
            if compose("cp", "caddy:/data/caddy/pki/authorities/local/root.crt", str(trust), check=False).returncode == 0:
                break
            time.sleep(.2)
        ctx = ssl.create_default_context(cafile=str(trust))

        def public(path, data=None, method=None, headers=None):
            try:
                with urlopen(Request(base + path, data=data, method=method, headers=headers or {}), context=ctx, timeout=10) as result:
                    return result.status, result.read()
            except HTTPError as error:
                return error.code, error.read()

        assert public("/api/setup/admin", b"{}")[0] == 403
        assert public("/api/setup/status")[0] == 503
        subprocess.run([stack / "start.sh", "--rancher"], env=env, check=True, capture_output=True, timeout=180)
        address = compose("port", "caddy", "443").stdout.decode().strip()
        base = "https://localhost:" + address.rsplit(":", 1)[1]
        assert public("/api/setup/status") == (200, b"true")
        assert public("/ui/index.html")[0] == 200
        credential = json.loads(compose("run", "--rm", "--no-deps", "--entrypoint", "cat",
                                        "local-admin", "/state/initial-api-credential.json").stdout)
        basic = base64.b64encode((credential["clientId"] + ":" + credential["clientSecret"]).encode()).decode()
        def authorize():
            status, body = public("/token", b"grant_type=client_credentials", headers={"Authorization": "Basic " + basic,
                                    "Content-Type": "application/x-www-form-urlencoded"})
            assert status == 200
            return {"Authorization": "Bearer " + json.loads(body)["access_token"], "Content-Type": "application/json"}
        bearer = authorize()
        status, body = public("/api/v1/sessions", b'{"projectName":"Retained verification run"}',
                              headers={**bearer, "X-CTD-Protocol": "1"})
        assert status == 201
        run = "/api/v1/sessions/" + json.loads(body)["sessionId"]
        contents = b"persistent local blob"
        digest = hashlib.sha256(contents).hexdigest()
        assert public(run + "/cache/missing", json.dumps({"digests":[digest]}).encode(), headers=bearer)[0] == 200
        assert public(run + "/cache/blobs/" + digest, contents, "PUT", bearer)[0] == 201
        assert public(run + "/complete", b'{}', headers=bearer)[0] == 200
        compose("up", "--no-build", "-d", "--force-recreate", "--wait", "postgres", "coordinator")
        compose("run", "--rm", "--no-deps", "local-admin")
        assert public("/api/setup/status") == (200, b"true")
        status, body = public(run, headers=authorize())
        assert status == 200 and json.loads(body)["session"]["status"] == "PASSED"
        blob = compose("exec", "-T", "coordinator", "find", "/var/lib/citrus/blobs", "-type", "f", "-name", digest).stdout.decode().strip()
        assert blob and hashlib.sha256(compose("exec", "-T", "coordinator", "cat", blob).stdout).hexdigest() == digest
        # Replace only this test project's database behind its still-running proxy.
        compose("rm", "-s", "-f", "postgres", "coordinator")
        subprocess.run(["docker", "volume", "rm", project + "_postgres-data"], check=True, capture_output=True)
        compose("up", "--no-build", "-d", "--wait", "postgres", "coordinator")
        assert public("/api/setup/status")[0] == 503
        assert public("/api/setup/admin", b"{}")[0] == 403
    except subprocess.CalledProcessError as error:
        raise RuntimeError((error.stderr or b"").decode()[-2000:]) from None
    finally:
        compose("down", "--volumes", "--remove-orphans", check=False)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temp:
        verify(Path(temp))
    print("Private bootstrap, public readiness and volume retention passed.")
