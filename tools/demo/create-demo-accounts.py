#!/usr/bin/env python3
"""Creates NELA's two demo accounts with a complete demo house, for showing NELA to landlords, the lawyer
or beta testers.

    python tools/demo/create-demo-accounts.py                       # local stack: API on :8180, Mailpit on :8035
    NELA_DEMO_PASSWORD=<password> python tools/demo/create-demo-accounts.py \
        --base https://staging.nela-app.de --mailpit <staging Mailpit API>

Accounts (both log in to the same landlord account):
  - demo-vermieterin@example.org  owner  ("Vermieterin")
  - demo-helfer@example.org       helper ("Helfer"), invited by the owner

Demo data: a three-flat house in Leipzig with gas central heating.
  - 2027: costs with receipts-free entries, metering-service heating results, CO2, one tenant change;
    finalised as "Fassung 1", delivered (email, post, hand) and one tenant's objection recorded.
  - 2028: started with "Nächstes Jahr starten": recurring costs as drafts (CE-07), meters and readings (PT-05),
    the HeizkostenV split (CA-05) and a water cost by meter readings.

Only for the local stack (localhost) and staging hosts (staging.*); every other address is refused. On the
local stack the password defaults to the one in docs/running.md; anywhere else it must be given with
--password or NELA_DEMO_PASSWORD, so no password that works on staging is in the repository. Running it twice
is harmless: if the owner can already sign in, nothing is created. Standard library only.
"""
import argparse
import http.cookiejar
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

OWNER = "demo-vermieterin@example.org"
HELPER = "demo-helfer@example.org"
LOCAL_PASSWORD = "Lindenstrasse-Demo-2027!nela"  # local stack only, see docs/running.md
LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1"}
PASSWORD = LOCAL_PASSWORD  # set by main()


def target_is_local(base):
    """True for the local stack, False for a staging host; refuses everything else (production included)."""
    host = (urllib.parse.urlsplit(base).hostname or "").lower()
    if host in LOCAL_HOSTS:
        return True
    if host.startswith("staging."):
        return False
    raise SystemExit(f"refusing to create demo accounts on {host or base!r}: only localhost and staging.* hosts")


def demo_password(local, given):
    """The password given (argument or NELA_DEMO_PASSWORD); only the local stack has a default."""
    if given:
        if len(given) < 12:
            raise SystemExit("the demo password needs at least 12 characters")
        return given
    if local:
        return LOCAL_PASSWORD
    raise SystemExit("staging needs a demo password: --password or NELA_DEMO_PASSWORD")


class Api:
    """One browser session: cookies, CSRF header, its own simulated client IP (rate limits)."""

    def __init__(self, base, ip):
        self.base = base.rstrip("/") + "/api/v1"
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.ip = ip

    def call(self, method, path, body=None, headers=None, ok=(200, 201, 202, 204)):
        if method != "GET" and not any(c.name == "XSRF-TOKEN" for c in self.jar):
            self.call("GET", "/auth/session")
        xsrf = next((c.value for c in self.jar if c.name == "XSRF-TOKEN"), "")
        req = urllib.request.Request(self.base + path, method=method,
                                     data=json.dumps(body).encode() if body is not None else None)
        req.add_header("Content-Type", "application/json")
        req.add_header("X-XSRF-TOKEN", urllib.parse.unquote(xsrf))
        req.add_header("X-Forwarded-For", self.ip)
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        try:
            with self.opener.open(req) as resp:
                text = resp.read().decode()
                return resp.status, (json.loads(text) if text else {}), resp.headers
        except urllib.error.HTTPError as e:
            text = e.read().decode()
            if e.code in ok:
                return e.code, (json.loads(text) if text else {}), e.headers
            raise SystemExit(f"{method} {path} -> {e.code} {text}")

    def create(self, path, body):
        return self.call("POST", path, body, {"Idempotency-Key": str(uuid.uuid4())})[1]

    def get(self, path):
        return self.call("GET", path)[1]

    def etag(self, path):
        return self.call("GET", path)[2]["ETag"]


def mail_token(mailpit, address, subject):
    query = urllib.parse.quote(f'to:"{address}" subject:"{subject}"')
    for _ in range(80):
        found = json.load(urllib.request.urlopen(f"{mailpit}/api/v1/search?query={query}"))
        if found.get("messages"):
            message = json.load(urllib.request.urlopen(f"{mailpit}/api/v1/message/{found['messages'][0]['ID']}"))
            match = re.search(r"token=([A-Za-z0-9_-]+)", message["Text"])
            if match:
                return match.group(1)
        time.sleep(0.5)
    raise SystemExit(f"no mail '{subject}' to {address} in Mailpit ({mailpit})")


def login(api, email):
    status, body, _ = api.call("POST", "/auth/login", {"email": email, "password": PASSWORD}, ok=(200, 401, 403, 429))
    return status == 200 and body.get("state") == "AUTHENTICATED"


def cost(api, period, category, description, amount, key=None, **extra):
    body = {"category": category, "description": description, "amount": amount, "passableAmount": extra.pop("passable", amount),
            "labourAmount": extra.pop("labour", "0.00"), "key": key or {"type": "LIVING_AREA"}}
    body.update(extra)
    return api.create(f"/periods/{period}/costs", body)


def meter(api, prop, unit, type_, label, *readings):
    m = api.create(f"/properties/{prop}/meters", {"unitId": unit, "type": type_, "label": label} if unit else {"type": type_, "label": label})
    for day, value in readings:
        api.call("PUT", f"/meters/{m['id']}/readings/{day}", {"value": value}, {"If-Match": '"0"'})
    return m


def main():
    args = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    args.add_argument("--base", default="http://localhost:8180", help="NELA API or web origin (default: local API)")
    args.add_argument("--mailpit", default="http://localhost:8035", help="Mailpit web/API origin")
    args.add_argument("--password", default=os.environ.get("NELA_DEMO_PASSWORD"),
                      help="password for both accounts (default: NELA_DEMO_PASSWORD; on localhost the local one)")
    opts = args.parse_args()
    global PASSWORD
    PASSWORD = demo_password(target_is_local(opts.base), opts.password)

    owner = Api(opts.base, "10.77.0.1")
    if login(owner, OWNER):
        print(f"Demo accounts already exist on {opts.base}; nothing created.")
        print_credentials()
        return

    # 1. Owner signs up and confirms the address.
    policy = owner.get("/auth/signup-policy")
    owner.call("POST", "/auth/signup", {"email": OWNER, "password": PASSWORD, "displayName": "Erika Vermieterin",
                                        "accountName": "Demo – Lindenstraße 5", "termsAccepted": True,
                                        "termsVersion": policy["termsVersion"]})
    owner.call("POST", "/auth/verify-email", {"token": mail_token(opts.mailpit, OWNER, "bestätigen")})
    if not login(owner, OWNER):
        raise SystemExit("owner login failed after sign-up")
    print("owner signed up")

    # 2. House, flats, tenancies (one tenant change in the Obergeschoss on 1 July 2027).
    prop = owner.create("/properties", {"street": "Lindenstraße 5", "postalCode": "04109", "city": "Leipzig",
                                        "totalLivingArea": "210.00", "heatingType": "CENTRAL", "energySource": "ERDGAS",
                                        "heatingInstalledOn": "2015-10-01"})["id"]
    units = {}
    for name, area, occupants in [("Erdgeschoss", "72.00", 2), ("Obergeschoss", "58.00", 1), ("Dachgeschoss", "80.00", 3)]:
        units[name] = owner.create(f"/properties/{prop}/units", {"name": name, "livingArea": area, "occupants": occupants})["id"]

    def tenancy(unit, names, start, end=None, op="60.00", heat="90.00", email=None, occupants=None):
        body = {"tenantNames": names, "startDate": start, "prepayments": [{"validFrom": start, "operatingCosts": op, "heating": heat}]}
        if end:
            body["endDate"] = end
        if email:
            body["email"] = email
        if occupants:
            body["occupants"] = occupants
        return owner.create(f"/units/{units[unit]}/tenancies", body)["id"]

    tenancy("Erdgeschoss", ["Anna Erdmann"], "2024-01-01", email="anna.erdmann@example.org", op="75.00", heat="95.00")
    tenancy("Obergeschoss", ["Ben Ober"], "2023-05-01", end="2027-06-30", op="55.00", heat="70.00")
    tenancy("Obergeschoss", ["Clara Weiß"], "2027-07-01", op="60.00", heat="75.00")
    tenancy("Dachgeschoss", ["Dieter und Dora Dach"], "2022-03-01", op="85.00", heat="110.00", occupants=3)
    print("house, flats and tenancies entered")

    # 3. Period 2027: costs, metering-service heating, CO2.
    p27 = owner.create(f"/properties/{prop}/periods", {"dateFrom": "2027-01-01", "dateTo": "2027-12-31"})["id"]
    cost(owner, p27, "GRUNDSTEUER", "Grundsteuer 2027", "630.00", supplier="Stadt Leipzig")
    cost(owner, p27, "VERSICHERUNG", "Gebäudeversicherung 2027", "912.50", supplier="Beispiel Versicherung AG")
    cost(owner, p27, "WASSERVERSORGUNG", "Wasser und Abwasser 2027", "1240.00", supplier="Leipziger Wasserwerke")
    cost(owner, p27, "STRASSENREINIGUNG_MUELL", "Müllabfuhr 2027", "961.60", {"type": "OCCUPANTS"})
    cost(owner, p27, "BELEUCHTUNG", "Allgemeinstrom 2027", "365.00", {"type": "UNITS"})
    cost(owner, p27, "HAUSWART", "Hausmeisterdienst 2027", "1000.00", passable="700.00", labour="600.00", labourType="HOUSEHOLD_SERVICES")
    cost(owner, p27, "INSTANDHALTUNG", "Reparatur Dachrinne", "480.00")
    heating = owner.etag(f"/periods/{p27}/heating")
    owner.call("PUT", f"/periods/{p27}/heating", {"provider": "Messdienst Beispiel GmbH", "results": [
        {"unitId": units["Erdgeschoss"], "heating": "980.00", "hotWater": "310.00"},
        {"unitId": units["Obergeschoss"], "heating": "720.00", "hotWater": "190.00"},
        {"unitId": units["Dachgeschoss"], "heating": "1100.00", "hotWater": "420.00"}]}, {"If-Match": heating})
    owner.call("PATCH", f"/periods/{p27}", {"co2Cost": "420.00", "co2EmissionsKg": "4200.00", "surchargePercent": "5.00"},
               {"If-Match": owner.etag(f"/periods/{p27}")})
    print("2027 costs, heating and CO2 entered")

    # 4. Sender, finalise, wait for the PDFs, deliver, record an objection.
    owner.call("PUT", "/statement-settings", {"senderName": "Erika Vermieterin", "street": "Lindenstraße 1", "postalCode": "04109",
                                              "city": "Leipzig", "email": OWNER, "iban": "DE89 3704 0044 0532 0130 00",
                                              "traceAppendix": True}, {"If-Match": owner.etag("/statement-settings")})
    version = owner.create(f"/periods/{p27}/finalise", {})
    for _ in range(150):
        version = owner.get(f"/statements/{version['id']}")
        if version.get("documentsReady"):
            break
        time.sleep(1)
    else:
        raise SystemExit("statement PDFs not rendered after 150 s: is the worker running?")
    tenants = {t["tenantNames"][0]: t["id"] for t in version["tenants"]}
    delivered_on = time.strftime("%Y-%m-%d")
    owner.create(f"/statements/{version['id']}/deliveries", {"tenantStatementId": tenants["Anna Erdmann"], "channel": "EMAIL"})
    owner.create(f"/statements/{version['id']}/deliveries", {"tenantStatementId": tenants["Ben Ober"], "channel": "POST", "deliveredOn": delivered_on})
    owner.create(f"/statements/{version['id']}/deliveries", {"tenantStatementId": tenants["Clara Weiß"], "channel": "HAND", "deliveredOn": delivered_on})
    owner.call("PUT", f"/tenant-statements/{tenants['Ben Ober']}/objection",
               {"receivedOn": delivered_on, "outcome": "OPEN", "note": "Fragt nach der Höhe der Grundsteuer."}, {"If-Match": '"0"'})
    print("2027 finalised as Fassung 1, delivered, one objection recorded")

    # 5. Next year: 2028 with drafts, meters, readings, HeizkostenV split.
    p28 = owner.create(f"/periods/{p27}/next", {})["id"]
    y0, y1 = "2027-12-31", "2028-12-31"
    for unit, cold, hot, heat in [("Erdgeschoss", ("100", "145.5"), ("40", "62"), ("12000", "17200")),
                                  ("Obergeschoss", ("50.25", "80.25"), ("30", "41.5"), ("8000", "11100")),
                                  ("Dachgeschoss", ("210", "265.125"), ("55", "85"), ("20000", "26900"))]:
        meter(owner, prop, units[unit], "COLD_WATER", "Kaltwasser Bad", (y0, cold[0]), (y1, cold[1]))
        meter(owner, prop, units[unit], "HOT_WATER", "Warmwasser Bad", (y0, hot[0]), (y1, hot[1]))
        meter(owner, prop, units[unit], "HEAT", "Wärmezähler", (y0, heat[0]), (y1, heat[1]))
    meter(owner, prop, None, "HOT_WATER_HEAT", "Wärmezähler Warmwasserbereitung", (y0, "5000"), (y1, "15000"))
    cost(owner, p28, "WASSERVERSORGUNG", "Wasser und Abwasser 2028", "1290.00", {"type": "METER", "meterType": "COLD_WATER"})
    cost(owner, p28, "HEIZUNG_UND_WARMWASSER", "Erdgas 2028", "6000.00", supplier="Stadtwerke Leipzig")
    owner.call("PATCH", f"/periods/{p28}", {"surchargePercent": "5.00", "co2Cost": "600.00", "co2EmissionsKg": "4200.00",
                                            "heatingCostSplit": {"heatingByConsumptionPercent": "70", "hotWaterByConsumptionPercent": "50",
                                                                 "heatingMeterType": "HEAT", "hotWaterMethod": "MEASURED",
                                                                 "fuelQuantity": "60000", "fuelUnit": "KWH_GROSS"}},
               {"If-Match": owner.etag(f"/periods/{p28}")})
    drafts = sum(1 for c in owner.get(f"/periods/{p28}/costs") if c.get("draft"))
    print(f"2028 started: {drafts} drafts from last year, 10 meters with readings, HeizkostenV split on")

    # 6. The owner invites the helper; the helper signs up with the invitation.
    owner.create("/account/invitations", {"email": HELPER})
    helper = Api(opts.base, "10.77.0.2")
    helper.call("POST", "/auth/signup", {"email": HELPER, "password": PASSWORD, "displayName": "Hanna Helfer",
                                         "termsAccepted": True, "termsVersion": policy["termsVersion"],
                                         "invitationToken": mail_token(opts.mailpit, HELPER, "lädt Sie")})
    if not login(helper, HELPER):
        raise SystemExit("helper login failed after accepting the invitation")
    print("helper invited and signed up")
    print_credentials()


def print_credentials():
    print()
    print("Demo accounts (local/staging only):")
    print(f"  Vermieterin (owner): {OWNER}")
    print(f"  Helfer (helper):     {HELPER}")
    print(f"  Password (both):     {PASSWORD if PASSWORD == LOCAL_PASSWORD else 'the one you gave'}")


if __name__ == "__main__":
    sys.exit(main())
