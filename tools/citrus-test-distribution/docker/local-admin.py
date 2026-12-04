# Copyright the original author or authors.
# Licensed under the Apache License, Version 2.0.

"""Onboard the first administrator of the local development Compose stack."""
import fcntl
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import secrets
import ssl
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import HTTPCookieProcessor, HTTPRedirectHandler, HTTPSHandler, Request, build_opener

STATE = Path("/state")
LOGIN = STATE / "login.json"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def save(path, value):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value) + "\n")
    temporary.replace(path)


def verify_existing(client, base, login):
    form = urlencode({"username": login["email"], "password": login["password"]}).encode()
    with client.open(Request(base + "/api/authenticate", data=form), timeout=15):
        pass
    with client.open(base + "/api/account", timeout=15) as response:
        account = json.load(response)
    logout = Request(base + "/api/logout", data=b"", headers={"X-CSRF-Token": account["csrfToken"]})
    with client.open(logout, timeout=15):
        pass
    if account["email"] != login["email"] or "ROLE_ADMIN" not in account["authorities"]:
        raise SystemExit("The configured login must be an active local administrator.")


def onboard():
    client = build_opener(NoRedirect(), HTTPCookieProcessor(CookieJar()),
                          HTTPSHandler(context=ssl.create_default_context(cafile="/tls/ca.pem")))
    base = "https://coordinator:8765"
    with client.open(base + "/api/setup/status", timeout=15) as response:
        initialized = json.load(response)
    if type(initialized) is not bool:
        raise SystemExit("Unexpected coordinator setup status.")
    saved = json.loads(LOGIN.read_text()) if LOGIN.exists() else None
    password = os.environ.get("CITRUS_DIST_LOCAL_ADMIN_PASSWORD")
    email = os.environ["CITRUS_DIST_LOCAL_ADMIN_EMAIL"].strip().lower()
    if password:
        login = {"email": email, "password": password}
    elif saved or initialized:
        login = saved
    else:
        login = {"email": email, "password": "Ct9!" + secrets.token_urlsafe(32)}
    if initialized:
        if login is not None:
            verify_existing(client, base, login)
        if not LOGIN.exists() or login != saved:
            save(LOGIN, login)
        print("First administrator already onboarded.")
        return
    # A restart between the HTTP commit and its response must retain the chosen password.
    save(LOGIN, login)
    request = Request(base + "/api/setup/admin", data=json.dumps(login).encode(),
                      headers={"Content-Type": "application/json"})
    try:
        with client.open(request, timeout=30) as response:
            save(STATE / "initial-api-credential.json", json.load(response))
    except HTTPError as error:
        if error.code == 400:
            LOGIN.unlink()
        raise
    with client.open(base + "/api/setup/status", timeout=15) as response:
        if json.load(response) is not True:
            raise SystemExit("Coordinator did not confirm private onboarding.")
    verify_existing(client, base, login)
    print("First administrator onboarded.")


if __name__ == "__main__":
    os.umask(0o077)
    with (STATE / ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            onboard()
        except HTTPError as error:
            raise SystemExit(f"Local administrator onboarding failed (HTTP {error.code}).")
