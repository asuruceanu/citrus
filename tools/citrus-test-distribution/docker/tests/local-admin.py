# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

"""Check first launch, repeat deployment and browser sign-in on a private Compose database."""
import base64
import json
import os
import secrets
import subprocess
import tempfile
from pathlib import Path

from authentication import create_tls

STACK = Path(__file__).resolve().parents[1]
project = "ctd-onboarding-" + secrets.token_hex(5)
env = {**os.environ, "CITRUS_DIST_HOST_PORT": "0", "CITRUS_DIST_PUBLIC_ORIGIN": "",
       "CITRUS_DIST_LOCAL_ADMIN_EMAIL": "compose-admin@example.org", "CITRUS_DIST_LOCAL_ADMIN_PASSWORD": ""}

with tempfile.TemporaryDirectory() as temporary:
    directory = Path(temporary)
    cert, key, ca = create_tls(directory)
    env.update(CITRUS_DIST_SERVER_CERT_FILE=str(cert), CITRUS_DIST_SERVER_KEY_FILE=str(key),
               CITRUS_DIST_CA_FILE=str(ca), CITRUS_DIST_JDBC_PASSWORD=secrets.token_hex(16),
               CITRUS_DIST_ENCRYPTION_KEY="base64:" + base64.b64encode(secrets.token_bytes(32)).decode())
    override = directory / "images.yaml"
    coordinator_image = env.get("CTD_TEST_COORDINATOR_IMAGE", "citrus-test-distribution-coordinator:latest")
    override.write_text(json.dumps({"services": {"coordinator": {"image": coordinator_image}}}))
    compose = ["docker", "compose", "-p", project, "-f", str(STACK / "compose.yaml"), "-f", str(override)]

    def run(*args):
        return subprocess.run([*compose, *args], env=env, capture_output=True, text=True, check=True).stdout

    def onboard():
        run("up", "--no-build", "-d", "--wait", "coordinator")
        run("run", "--rm", "--no-deps", "local-admin")

    def accounts():
        return run("exec", "-T", "postgres", "psql", "-U", "citrus", "-d", "citrus_dist", "-Atc",
                   "SELECT account_id FROM dist_accounts ORDER BY account_id").strip().splitlines()

    try:
        onboard()
        first = accounts()
        assert len(first) == 1
        for attempt in range(2):
            if attempt:
                run("restart", "coordinator")
                onboard()
            assert accounts() == first
            run("up", "--no-build", "-d", "local-admin")
            run("wait", "local-admin")
            run("cp", "local-admin:/state/login.json", str(directory / "login.json"))
            login = json.loads((directory / "login.json").read_text())
            assert login["email"] == env["CITRUS_DIST_LOCAL_ADMIN_EMAIL"]
            run("cp", "coordinator:/tls/ca.pem", str(directory / "ca.pem"))
            run("cp", "coordinator:/tls/server.pem", str(directory / "server.pem"))
            address = run("port", "coordinator", "8765").strip()
            result = subprocess.run(["node", str(STACK / "open-dashboard.mjs"), "https://" + address,
                                     str(directory / "server.pem"), "--headless"],
                                    input=json.dumps(login), text=True, capture_output=True,
                                    env={**os.environ, "NODE_EXTRA_CA_CERTS": str(directory / "ca.pem")}, timeout=35)
            assert result.returncode == 0, result.stderr
            assert "Signed in" in result.stdout
        # A typo when attaching to an existing deployment must preserve its working local login.
        env["CITRUS_DIST_LOCAL_ADMIN_PASSWORD"] = "Wrong-A9!" + secrets.token_hex(12)
        refused = subprocess.run([*compose, "run", "--rm", "--no-deps", "local-admin"],
                                 env=env, capture_output=True)
        assert refused.returncode != 0
        run("cp", "local-admin:/state/login.json", str(directory / "saved.json"))
        assert json.loads((directory / "saved.json").read_text()) == login
        # A retry must also verify a saved login when a different first admin completed setup.
        candidate = directory / "candidate.json"
        candidate.write_text(json.dumps({"email": "other@example.org", "password": env["CITRUS_DIST_LOCAL_ADMIN_PASSWORD"]}))
        run("cp", str(candidate), "local-admin:/state/login.json")
        env["CITRUS_DIST_LOCAL_ADMIN_PASSWORD"] = ""
        refused = subprocess.run([*compose, "run", "--rm", "--no-deps", "local-admin"],
                                 env=env, capture_output=True)
        assert refused.returncode != 0
        # Simulate a database that was initialized by hand, with no Compose login on record.
        run("run", "--rm", "--no-deps", "--entrypoint", "rm", "local-admin", "/state/login.json")
        env["CITRUS_DIST_LOCAL_ADMIN_PASSWORD"] = ""
        onboard()
        run("cp", "local-admin:/state/login.json", str(directory / "saved.json"))
        assert json.loads((directory / "saved.json").read_text()) is None
        env["CITRUS_DIST_LOCAL_ADMIN_PASSWORD"] = login["password"]
        onboard()
        run("cp", "local-admin:/state/login.json", str(directory / "saved.json"))
        assert json.loads((directory / "saved.json").read_text()) == login
        assert accounts() == first
        print("Fresh Compose setup and repeat deployment opened the authenticated dashboard.")
    finally:
        subprocess.run([*compose, "down", "--volumes"], env=env, capture_output=True)
