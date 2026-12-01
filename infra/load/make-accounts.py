#!/usr/bin/env python3
"""Creates verified test accounts for the load test (infra/load/season.js) and prints LOAD_ACCOUNTS.

    python3 infra/load/make-accounts.py --base http://localhost:3100 --mailpit http://localhost:8035 --count 10

Only for the local stack and staging (Mailpit or a test mailbox reachable through its API). Never
against production. Standard library only.
"""
import argparse
import http.cookiejar
import json
import re
import time
import urllib.parse
import urllib.request
import uuid

PASSWORD = "last-test-passphrase-2027"


def session(base, ip):
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))

    def call(method, path, body=None):
        xsrf = next((c.value for c in jar if c.name == "XSRF-TOKEN"), "")
        req = urllib.request.Request(base + path, method=method, data=json.dumps(body).encode() if body is not None else None)
        req.add_header("Content-Type", "application/json")
        req.add_header("X-XSRF-TOKEN", urllib.parse.unquote(xsrf))
        req.add_header("X-Forwarded-For", ip)
        with opener.open(req) as resp:
            text = resp.read().decode()
            return json.loads(text) if text else {}

    return call


def token(mailpit, email):
    query = urllib.parse.quote(f'to:"{email}" subject:"bestätigen"')
    for _ in range(60):
        found = json.load(urllib.request.urlopen(f"{mailpit}/api/v1/search?query={query}"))
        if found.get("messages"):
            message = json.load(urllib.request.urlopen(f"{mailpit}/api/v1/message/{found['messages'][0]['ID']}"))
            match = re.search(r"token=([A-Za-z0-9_-]+)", message["Text"])
            if match:
                return match.group(1)
        time.sleep(0.5)
    raise SystemExit(f"no verification mail for {email}")


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--base", default="http://localhost:3100")
    args.add_argument("--mailpit", default="http://localhost:8035")
    args.add_argument("--count", type=int, default=10)
    opts = args.parse_args()
    if "nela-app.de" in opts.base and "staging" not in opts.base:
        raise SystemExit("refusing to create load-test accounts in production")
    accounts = []
    for i in range(opts.count):
        call = session(opts.base + "/api/v1", f"10.66.{i // 250}.{i % 250 + 1}")
        email = f"load-{uuid.uuid4().hex[:8]}@example.org"
        policy = call("GET", "/auth/signup-policy")
        call("GET", "/auth/session")
        call("POST", "/auth/signup", {"email": email, "password": PASSWORD, "displayName": f"Last {i}", "accountName": f"Last {i}",
                                       "termsAccepted": True, "termsVersion": policy["termsVersion"]})
        call("POST", "/auth/verify-email", {"token": token(opts.mailpit, email)})
        accounts.append(f"{email}:{PASSWORD}")
    print("LOAD_ACCOUNTS=" + ",".join(accounts))


if __name__ == "__main__":
    main()
