# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

"""Check which capabilities the provisioner saves on the local Compose pool."""
import importlib.util
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[1] / "provision-pool.py"
spec = importlib.util.spec_from_file_location("provision_pool", SCRIPT)
provisioner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(provisioner)


class Coordinator:
    """Answers the provisioner's requests and records what it writes."""

    def __init__(self, pools):
        self.pools = pools
        self.writes = []

    def open(self, request, timeout):
        path = request.full_url.removeprefix("https://coordinator.test")
        body = json.loads(request.data) if request.data and path != "/token" else None
        if path == "/token":
            answer = {"access_token": "token"}
        elif path == "/api/v1/agent-pools" and body is None:
            answer = self.pools
        elif path.endswith("/keys"):
            answer = {"metadata": {"keyId": "key-1"}, "secretKey": "secret"}
        else:
            self.writes.append((request.get_method(), body["capabilities"]))
            answer = {"pool": {"poolId": "pool-1"}}
        return io.BytesIO(json.dumps(answer).encode())


class ProvisionPoolTest(unittest.TestCase):

    def provision(self, *existing):
        coordinator = Coordinator([{"poolId": "pool-1", "displayName": "Local Docker", "capabilities": capabilities}
                                   for capabilities in existing])
        environment = {"CITRUS_DIST_COORDINATOR_URL": "https://coordinator.test",
                       "CITRUS_DIST_PROVISIONER_CLIENT_ID": "client", "CITRUS_DIST_PROVISIONER_CLIENT_SECRET": "secret"}
        with tempfile.TemporaryDirectory() as directory, mock.patch.dict(os.environ, environment), \
                mock.patch.object(provisioner, "CREDENTIALS", Path(directory) / "credentials"), \
                mock.patch.object(provisioner, "build_opener", return_value=coordinator), \
                mock.patch.object(provisioner.os, "chown"):
            os.environ.pop("CITRUS_DIST_CA_FILE", None)
            previous = os.umask(0o077)
            try:
                provisioner.provision()
            finally:
                os.umask(previous)
        return coordinator.writes

    def test_new_pool_declares_only_docker(self):
        self.assertEqual(self.provision(), [("POST", {"docker": "true"})])

    def test_pool_without_capabilities_gets_only_docker(self):
        self.assertEqual(self.provision({}), [("PUT", {"docker": "true"})])

    def test_saved_capabilities_stay_when_docker_is_added(self):
        self.assertEqual(self.provision({"citrus.workspace.v1": "true", "jdk": "21"}),
                         [("PUT", {"citrus.workspace.v1": "true", "jdk": "21", "docker": "true"})])

    def test_pool_with_docker_is_left_alone(self):
        self.assertEqual(self.provision({"citrus.workspace.v1": "true", "docker": "true"}), [])


if __name__ == "__main__":
    unittest.main()
