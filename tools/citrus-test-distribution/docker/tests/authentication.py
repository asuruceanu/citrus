# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

"""Exercise the packaged Compose coordinator, pool provisioner and worker over a temporary CA."""
from concurrent.futures import ThreadPoolExecutor
import base64
import hashlib
import http.cookiejar
import json
import os
from pathlib import Path
import secrets
import ssl
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, build_opener, HTTPCookieProcessor, HTTPSHandler

STACK = Path(__file__).resolve().parents[1]


def create_tls(directory):
    cert = directory / "server.pem"
    key = directory / "server.key"
    ca = directory / "ca.pem"

    def openssl(*args):
        subprocess.run(["openssl", *args], cwd=directory, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, check=True)

    openssl("req", "-x509", "-nodes", "-newkey", "rsa:2048", "-days", "1", "-subj", "/CN=CTD test CA",
            "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign",
            "-keyout", "ca.key", "-out", ca)
    openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=coordinator", "-keyout", key, "-out", "server.csr")
    (directory / "san").write_text("basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nauthorityKeyIdentifier=keyid\nsubjectAltName=DNS:coordinator,IP:127.0.0.1\n")
    openssl("x509", "-req", "-CA", ca, "-CAkey", "ca.key", "-CAcreateserial", "-days", "1", "-in", "server.csr",
            "-extfile", "san", "-out", cert)
    # The private temporary parent prevents access by other host users. Container UID 10001 reads this bind mount.
    key.chmod(0o644)
    return cert, key, ca


def main(directory):
    cert, key, ca = create_tls(directory)
    env = {**os.environ, "CITRUS_DIST_SERVER_CERT_FILE": str(cert), "CITRUS_DIST_SERVER_KEY_FILE": str(key),
           "CITRUS_DIST_CA_FILE": str(ca), "CITRUS_DIST_HOST_PORT": "0", "CITRUS_DIST_WORKERS": "1",
           "CITRUS_DIST_AUDIT_RETENTION_DAYS": "7"}
    project = "ctd-auth-" + secrets.token_hex(5)
    command = ["docker", "compose", "-p", project, "-f", str(STACK / "compose.yaml")]
    override = env.get("CTD_TEST_COMPOSE_OVERRIDE")
    if override:
        command.extend(["-f", override])

    def compose(*args, check=True):
        return subprocess.run([*command, *args], env=env, check=check, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True, timeout=2400)

    try:
        settings = json.loads(compose("config", "--format", "json").stdout)
        assert settings["services"]["coordinator"]["environment"].get("CITRUS_DIST_AUDIT_RETENTION_DAYS") == "7"
        if not override:
            build = compose("build", "coordinator", "worker", check=False)
            if build.returncode:
                raise RuntimeError("Image build failed\n" + build.stderr[-4000:])
        compose("up", "--no-build", "-d", "--wait", "postgres", "coordinator")
        address = compose("port", "coordinator", "8765").stdout.strip()
        base = "https://" + address
        ctx = ssl.create_default_context(cafile=str(ca))
        browser = build_opener(HTTPSHandler(context=ctx), HTTPCookieProcessor(http.cookiejar.CookieJar()))

        def api(path, method="GET", data=None, headers=None, status=200):
            headers = dict(headers or {})
            if isinstance(data, dict):
                data = json.dumps(data).encode()
                headers["Content-Type"] = "application/json"
            req = Request(base + path, data=data, method=method, headers=headers)
            try:
                reply = browser.open(req, timeout=10)
            except HTTPError as error:
                reply = error
            with reply:
                assert reply.status == status, f"{method} {path} expected {status}, got {reply.status}"
                content = reply.read()
                return json.loads(content) if content and "json" in reply.headers.get("Content-Type", "") else content

        for handler, url in [(HTTPSHandler(), base), (HTTPSHandler(context=ctx), base.replace("127.0.0.1","localhost"))]:
            try:
                build_opener(handler).open(url + "/health", timeout=3)
            except URLError as e:
                assert isinstance(e.reason, ssl.SSLCertVerificationError), type(e.reason)
            else:
                raise AssertionError("Incorrect TLS trust or hostname was accepted")

        password = "Ct9-" + secrets.token_hex(18)
        ci = api("/api/setup/admin", "POST", {"email":"admin@example.org","password":password})
        api("/api/authenticate", "POST", ("username=admin%40example.org&password="+password).encode(),
            {"Content-Type":"application/x-www-form-urlencoded"})
        csrf = {"X-CSRF-Token": api("/api/account")["csrfToken"]}
        provisioner = api("/api/admin/provisioner-credentials", "POST",
                          {"name":"Compose", "poolNames":["Local Docker"]},csrf)
        env.update(CITRUS_DIST_PROVISIONER_CLIENT_ID=provisioner["clientId"],
                   CITRUS_DIST_PROVISIONER_CLIENT_SECRET=provisioner["clientSecret"])
        bad_url = compose("run","--rm","--no-deps","-e","CITRUS_DIST_COORDINATOR_URL=http://coordinator:8765",
                          "pool-init",check=False)
        assert bad_url.returncode != 0 and "requires an HTTPS" in bad_url.stderr
        with ThreadPoolExecutor(max_workers=2) as processes:
            attempts = [processes.submit(compose, "run", "--rm", "--no-deps", "pool-init") for _ in range(2)]
            for attempt in attempts:
                attempt.result()
        incomplete = directory / "missing-key-id"
        incomplete.write_text("test-pool\n\ninvalid-test-key\n")
        incomplete.chmod(0o644)
        bad_worker = compose("run", "--rm", "--no-deps", "-v", str(incomplete)+":/registration/credentials:ro",
                             "worker", check=False)
        assert bad_worker.returncode != 0 and "CITRUS_DIST_WORKER_REGISTRATION_KEY_ID" in bad_worker.stderr
        compose("up", "-d", "--no-build", "pool-init", "worker")
        for _ in range(100):
            if api("/api/v1/workers"):
                break
            time.sleep(.3)
        else:
            raise AssertionError("Worker did not register")
        pools = api("/api/v1/agent-pools")
        assert len(pools) == 1
        pool = "/api/v1/agent-pools/" + pools[0]["poolId"]
        keys = api(pool+"/keys")
        assert len(keys) == 1
        auth = {"Authorization":"Basic "+base64.b64encode((ci["clientId"]+":"+ci["clientSecret"]).encode()).decode(),
                "Content-Type":"application/x-www-form-urlencoded"}
        bearer = {"Authorization":"Bearer "+api("/token","POST",b"grant_type=client_credentials",auth)["access_token"],
                  "X-CTD-Protocol":"3"}
        run = "/api/v1/sessions/" + api("/api/v1/sessions","POST",{"projectName":"Compose transfer"},bearer,201)["sessionId"]
        contents = secrets.token_bytes(100)
        digest = hashlib.sha256(contents).hexdigest()
        assert api(run+"/cache/missing","POST",{"digests":[digest]},bearer)["missing"] == [digest]
        api(run+"/cache/blobs/"+digest,"PUT",contents,bearer,201)
        api(run+"/work","POST",{"submissionId":"compose","moduleName":"test","classpathArtifacts":[
            {"name":"input.dat","sha256":digest,"sizeBytes":len(contents),"kind":"REGULAR_FILE"}],
            "workUnits":[{"key":"probe","className":"fixture.TransferProbe","estimatedDurationMs":1}],
            "runner":{"contract":1,"artifacts":[
                {"name":"input.dat","sha256":digest,"sizeBytes":len(contents),"kind":"REGULAR_FILE"}]}},bearer)
        for _ in range(50):
            found = compose("exec","-T","worker","find","/var/lib/citrus/cache/blobs","-type","f","-name",digest,check=False)
            if found.stdout.strip():
                break
            time.sleep(.4)
        else:
            raise AssertionError("Assigned bytes did not arrive in the worker cache")
        saved = compose("exec", "-T", "worker", "cat", "/registration/credentials").stdout.splitlines()
        assert saved[:2] == [pools[0]["poolId"], keys[0]["keyId"]] and len(saved) == 3
        upgrade = {"X-CTD-Pool-Id": saved[0], "Authorization": "Bearer " + saved[2]}
        api("/ws/v1/worker", headers=upgrade, status=401)
        upgrade["X-CTD-Registration-Key-Id"] = "another-key"
        api("/ws/v1/worker", headers=upgrade, status=401)
        upgrade["X-CTD-Registration-Key-Id"] = saved[1]
        api(pool+"/keys/"+keys[0]["keyId"]+"/revoke","POST",{},csrf)
        api("/ws/v1/worker", headers=upgrade, status=401)
    finally:
        images = [] if override else ["--rmi", "local"]
        compose("down", "--volumes", "--remove-orphans", *images, check=False)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="ctd-compose-auth-") as tmp:
        main(Path(tmp))
