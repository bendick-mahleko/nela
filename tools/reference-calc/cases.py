"""Inputs of NELA's reference cases, with the warnings each case must raise.

The expected numbers are not written here: generate.py computes them with refcalc.py (independent
of the Kotlin engine) and writes the JSON files the engine's ReferenceCaseTest reads.
"""

P2026 = ["2026-01-01", "2026-12-31"]
P2027 = ["2027-01-01", "2027-12-31"]
AREA = {"totalLivingArea": "210"}


def units(custom=None, mea=False):
    u = [
        {"id": "W1", "name": "Erdgeschoss", "livingArea": "72", "occupants": 2},
        {"id": "W2", "name": "1. Obergeschoss", "livingArea": "58", "occupants": 1},
        {"id": "W3", "name": "Dachgeschoss", "livingArea": "80", "occupants": 3},
    ]
    for name, values in (custom or {}).items():
        for x, v in zip(u, values):
            x.setdefault("customKeys", {})[name] = v
    if mea:
        for x, v in zip(u, ["300", "250", "450"]):
            x["ownershipShare"] = v
    return u


def ten(id, unit, start="2025-01-01", end=None, prepay=None, **kw):
    t = {"id": id, "unit": unit, "tenants": ["Mieter " + id], "start": start, "end": end}
    if prepay is not None:
        t["prepayments"] = prepay
    t.update(kw)
    return t


def pp(frm, op, heat="0"):
    return {"from": frm, "operating": op, "heating": heat}


def cost(id, cat, desc, amount, key=None, **kw):
    c = {"id": id, "category": cat, "description": desc, "amount": amount, "key": key or {"type": "LIVING_AREA"}}
    c.update(kw)
    return c


def gas(**kw):
    p = dict(AREA)
    p["energySource"] = "ERDGAS"
    p.update(kw)
    return p


WASSER = cost("C1", "WASSERVERSORGUNG", "Wasser", "1240.00")
GRUND = cost("C2", "GRUNDSTEUER", "Grundsteuer", "630.00")
MUELL = cost("C9", "STRASSENREINIGUNG_MUELL", "Müllabfuhr", "961.60", key={"type": "OCCUPANTS"})


def full_year(prepay=("60.00", "45.00", "60.00"), heat=("0", "0", "0")):
    return [ten("T%d" % (i + 1), "W%d" % (i + 1), prepay=[pp("2025-01-01", prepay[i], heat[i])]) for i in range(3)]


HEATING_3 = {"provider": "Messdienst Beispiel", "results": [
    {"unit": "W1", "heating": "900.00", "hotWater": "300.00"},
    {"unit": "W2", "heating": "700.00", "hotWater": "200.00"},
    {"unit": "W3", "heating": "1000.00", "hotWater": "400.00"}]}

cases = []


def case(id, title, requirements, input, warnings=(), rules="2027", blockers=False, extra=None, note=None):
    c = {"id": id, "title": title, "requirements": requirements, "rules": rules, "input": input,
         "manual": {"warnings": list(warnings), "noBlockers": not blockers}}
    if extra:
        c["manual"].update(extra)
    if note:
        c["note"] = note
    cases.append(c)


# --- Stage 2 cases (rc01-rc10), now against RuleSet2027 ------------------------------------------
case("rc01", "Ganzes Jahr, drei Wohnungen, Wohnfläche", ["CA-01", "CA-07", "CA-08", "BR-05"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": full_year(), "costs": [WASSER, GRUND]})
t = full_year(); t[1]["end"] = "2027-04-30"
case("rc02", "Auszug am 30. April, danach Leerstand", ["CA-02", "CA-03", "CR-02"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t, "costs": [WASSER, GRUND]})
t = full_year(); t[1]["end"] = "2027-04-30"; t.append(ten("T4", "W2", start="2027-06-01", prepay=[pp("2027-06-01", "45.00")]))
case("rc03", "Mieterwechsel mit einem Monat Leerstand", ["CA-02", "CA-03", "CR-06", "PT-03"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t, "costs": [WASSER, GRUND]})
case("rc04", "Versicherung Juli bis Juni, nach Tagen aufgeteilt", ["CE-04", "CR-03", "CR-04", "CR-05"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": full_year(("25.00", "20.00", "30.00")), "costs": [
         cost("C3", "VERSICHERUNG", "Gebäudeversicherung 2026/27", "912.50", billedFrom="2026-07-01", billedTo="2027-06-30"),
         cost("C4", "VERSICHERUNG", "Gebäudeversicherung 2027/28", "949.00", billedFrom="2027-07-01", billedTo="2028-06-30")]},
     extra={"trace": {"cost/C3/periodAmount": "452.5000", "cost/C4/periodAmount": "477.0929"}})
case("rc05", "Gartenpflege im Mietvertrag nicht vereinbart", ["PT-04", "OD-05"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": [ten("T1", "W1"), ten("T2", "W2"), ten("T3", "W3", notAgreed=["GARTENPFLEGE"])],
      "costs": [WASSER, cost("C5", "GARTENPFLEGE", "Gartenpflege", "420.00")]}, warnings=["PREPAYMENTS_MISSING"])
case("rc06", "Hauswartrechnung mit Reparaturanteil und Lohnanteil", ["CE-03", "CE-05", "BR-10", "OD-03"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": [ten("T1", "W1"), ten("T2", "W2"), ten("T3", "W3")], "costs": [
         cost("C6", "HAUSWART", "Hauswart", "1000.00", passable="700.00", labour="600.00", labourType="HOUSEHOLD_SERVICES")]})
case("rc07", "Nicht umlagefähige Kosten: Reparatur und Kabelfernsehen", ["BR-03", "BR-04", "CE-06"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": [ten("T1", "W1"), ten("T2", "W2"), ten("T3", "W3")], "costs": [
         WASSER, cost("C7", "INSTANDHALTUNG", "Reparatur Dachrinne", "500.00"), cost("C8", "KABELFERNSEHEN", "Kabelanschluss", "300.00")]},
     warnings=["COST_NOT_PASSABLE", "COST_NOT_PASSABLE_CABLE_TV"])
t = [ten("T1", "W1", occupants=2), ten("T2", "W2", end="2027-04-30", occupants=1), ten("T4", "W2", start="2027-06-01", occupants=2), ten("T3", "W3", occupants=3)]
case("rc08", "Alle Schlüssel: Personen, Einheiten, Verbrauch, Sonderschlüssel, MEA", ["CA-01", "CA-02", "CA-03"],
     {"period": P2027, "property": AREA, "units": units(custom={"Aufzug": ["0", "1", "1"]}, mea=True), "tenancies": t, "costs": [
         MUELL,
         cost("C10", "BELEUCHTUNG", "Allgemeinstrom", "365.00", key={"type": "UNITS"}),
         cost("C11", "WASSERVERSORGUNG", "Wasser", "1000.00", key={"type": "CONSUMPTION", "values": {"T1": "40", "T2": "10", "T4": "30", "T3": "70"}}),
         cost("C12", "AUFZUG", "Aufzug", "600.00", key={"type": "CUSTOM", "name": "Aufzug"}),
         cost("C13", "VERSICHERUNG", "Versicherung", "400.00", key={"type": "OWNERSHIP_SHARE"})]})
t = [ten("T1", "W1", prepay=[pp("2025-01-01", "60.00"), pp("2027-07-01", "70.00")]), ten("T2", "W2", prepay=[pp("2025-01-01", "45.00")]),
     ten("T5", "W3", start="2027-03-15", prepay=[pp("2027-03-15", "80.00")])]
case("rc09", "Vorauszahlungen: Erhöhung zum 1. Juli, Einzug am 15. März, Zuschlag 10 %", ["CR-06", "CA-07", "CA-08"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t, "costs": [WASSER], "suggestion": {"surchargePercent": "10", "roundTo": "1"}})
t = [ten("T1", "W1"), ten("T2", "W2", end="2028-02-29"), ten("T4", "W2", start="2028-03-01"), ten("T3", "W3")]
case("rc10", "Schaltjahr 2028 mit Heizkosten vom Messdienst", ["CR-05", "CA-04", "CA-02"],
     {"period": ["2028-01-01", "2028-12-31"], "property": AREA, "units": units(), "tenancies": t,
      "costs": [cost("C1", "WASSERVERSORGUNG", "Wasser", "1098.00")],
      "heating": {"provider": "Messdienst Beispiel", "results": [
          {"unit": "W1", "heating": "800.00", "hotWater": "200.00"}, {"unit": "W2", "heating": "732.00", "hotWater": "0.00"},
          {"unit": "W3", "tenancy": "T3", "heating": "900.00", "hotWater": "300.00"}]}},
     warnings=["HEATING_SPLIT_WITHOUT_READING"], rules="test",
     note="Periods ending in 2028 need RuleSet2028 (BR-08, after the lawyer's answer); the leap-year arithmetic is checked with the test rules.")

# --- CO2 step model (rc11-rc22): every step boundary, 210 m², gas heating -------------------------
for i, (kg, label) in enumerate([("11.99", "knapp unter 12"), ("12", "genau 12"), ("16.99", "knapp unter 17"), ("17", "genau 17"),
                                 ("22", "genau 22"), ("27", "genau 27"), ("32", "genau 32"), ("37", "genau 37"), ("42", "genau 42"),
                                 ("47", "genau 47"), ("51.99", "knapp unter 52"), ("52", "genau 52")]):
    emissions = str((__import__("decimal").Decimal(kg) * 210).normalize())
    case("rc%02d" % (11 + i), "CO2-Stufenmodell: %s kg CO2/m²/a" % label, ["CA-06", "BR-07"],
         {"period": P2027, "property": gas(), "units": units(), "tenancies": full_year(heat=("100.00", "75.00", "120.00")),
          "costs": [GRUND], "heating": HEATING_3, "co2": {"co2Cost": "420.00", "emissionsKg": emissions}})

# --- Further cases (rc23-rc34) --------------------------------------------------------------------
case("rc23", "Gasheizung ohne CO2-Angaben, sonstige Betriebskosten", ["BR-07", "BR-03"],
     {"period": P2027, "property": gas(), "units": units(), "tenancies": full_year(heat=("100.00", "75.00", "120.00")),
      "costs": [GRUND, cost("C14", "SONSTIGE", "Wartung Rauchwarnmelder", "150.00", key={"type": "UNITS"})], "heating": HEATING_3},
     warnings=["CO2_SPLIT_MISSING", "COST_OTHER_MUST_BE_NAMED"])
t = [ten("T1", "W1"), ten("T2", "W2", end="2027-03-31", occupants=1), ten("T4", "W2", start="2027-04-01", end="2027-08-31", occupants=2),
     ten("T5", "W2", start="2027-09-01", occupants=1), ten("T3", "W3")]
for x in t:
    x["prepayments"] = [pp(x["start"] if x["start"] > "2027-01-01" else "2025-01-01", "50.00", "70.00")]
case("rc24", "Zwei Mieterwechsel in einer Wohnung, Heizung nach Gradtagzahlen", ["CA-02", "CA-04", "PT-03"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t, "costs": [WASSER, GRUND, MUELL], "heating": HEATING_3},
     warnings=["HEATING_SPLIT_WITHOUT_READING"])
t = [ten("T1", "W1"), ten("T2", "W2"), ten("T3", "W3", start="2027-03-01", end="2027-10-31", prepay=[pp("2027-03-01", "70.00", "90.00")])]
case("rc25", "Leerstand am Anfang und am Ende des Jahres", ["CA-03", "CR-02", "CA-04"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t,
      "costs": [WASSER, cost("C10", "BELEUCHTUNG", "Allgemeinstrom", "365.00", key={"type": "UNITS"})], "heating": HEATING_3},
     warnings=["PREPAYMENTS_MISSING"])
case("rc26", "Hauswart und Gartenpflege mit Reparatur- und Lohnanteilen, Garten nicht vereinbart", ["CE-03", "CE-05", "PT-04", "BR-10"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": [ten("T1", "W1"), ten("T2", "W2"), ten("T3", "W3", notAgreed=["GARTENPFLEGE"])],
      "costs": [cost("C6", "HAUSWART", "Hauswart", "2400.00", passable="1800.00", labour="1500.00", labourType="HOUSEHOLD_SERVICES"),
                cost("C5", "GARTENPFLEGE", "Gartenpflege", "600.00", labour="450.00", labourType="HOUSEHOLD_SERVICES"),
                cost("C15", "SCHORNSTEINREINIGUNG", "Schornsteinfeger", "180.00", labour="120.00", labourType="TRADES")]},
     warnings=["PREPAYMENTS_MISSING"])
t = [ten("T1", "W1"), ten("T2", "W2", end="2027-06-30"), ten("T3", "W3")]
case("rc27", "Verbrauchsschlüssel mit Verbrauch im Leerstand", ["CA-01", "CA-03"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t, "costs": [
         cost("C11", "WASSERVERSORGUNG", "Wasser", "1311.00", key={"type": "CONSUMPTION", "values": {"T1": "55", "T2": "12", "vacancy:W2": "2", "T3": "61"}})]},
     warnings=["PREPAYMENTS_MISSING"])
t = [ten("T1", "W1", end="2027-05-15"), ten("T6", "W1", start="2027-05-16"), ten("T2", "W2"), ten("T3", "W3")]
case("rc28", "Miteigentumsanteile mit Mieterwechsel am 15. Mai", ["CA-01", "CA-02", "CE-04"],
     {"period": P2027, "property": AREA, "units": units(mea=True), "tenancies": t, "costs": [
         cost("C13", "VERSICHERUNG", "Versicherung 2027/28", "1460.00", key={"type": "OWNERSHIP_SHARE"}, billedFrom="2027-04-01", billedTo="2028-03-31"),
         cost("C2", "GRUNDSTEUER", "Grundsteuer", "630.00", key={"type": "OWNERSHIP_SHARE"})]},
     warnings=["PREPAYMENTS_MISSING"])
t = [ten("T1", "W1"), ten("T2", "W2"), ten("T3", "W3", end="2027-06-30"), ten("T7", "W3", start="2027-07-01")]
case("rc29", "Sonderschlüssel: Aufzug ohne Erdgeschoss, Garten nur Erdgeschoss", ["CA-01"],
     {"period": P2027, "property": AREA, "units": units(custom={"Aufzug": ["0", "1", "1"], "Garten": ["1", "0", "0"]}), "tenancies": t, "costs": [
         cost("C12", "AUFZUG", "Aufzug", "1020.00", key={"type": "CUSTOM", "name": "Aufzug"}),
         cost("C5", "GARTENPFLEGE", "Gartenpflege", "480.00", key={"type": "CUSTOM", "name": "Garten"})]},
     warnings=["PREPAYMENTS_MISSING"])
t = [ten("T1", "W1", prepay=[pp("2025-01-01", "80.00", "100.00"), pp("2027-05-16", "95.00", "120.00")]),
     ten("T2", "W2", prepay=[pp("2025-01-01", "60.00", "70.00")]), ten("T3", "W3", prepay=[pp("2025-01-01", "85.00", "110.00")])]
case("rc30", "Vorauszahlungen für Heizung, Änderung zur Monatsmitte", ["CR-06", "CA-07", "CA-08"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t, "costs": [WASSER, GRUND], "heating": HEATING_3,
      "suggestion": {"surchargePercent": "5", "roundTo": "5"}})
case("rc31", "Regelwerk 2026: Kabelfernsehen und sonstige Kosten", ["BR-03", "BR-04", "BR-05"],
     {"period": P2026, "property": AREA, "units": units(), "tenancies": [ten("T1", "W1"), ten("T2", "W2"), ten("T3", "W3")], "costs": [
         cost("C1", "WASSERVERSORGUNG", "Wasser", "1188.00"), cost("C8", "KABELFERNSEHEN", "Kabelanschluss", "270.00"),
         cost("C14", "SONSTIGE", "Wartung Rauchwarnmelder", "135.00", key={"type": "UNITS"})]},
     warnings=["COST_NOT_PASSABLE_CABLE_TV", "COST_OTHER_MUST_BE_NAMED", "PREPAYMENTS_MISSING"], rules="2026")
t = [ten("T1", "W1", prepay=[pp("2025-01-01", "60.00")]), ten("T2", "W2", end="2026-12-31", prepay=[pp("2025-01-01", "45.00")]),
     ten("T4", "W2", start="2027-02-01", prepay=[pp("2027-02-01", "50.00")]), ten("T3", "W3", prepay=[pp("2025-01-01", "60.00")])]
case("rc32", "Abrechnungszeitraum Juli bis Juni mit Mieterwechsel", ["BR-01", "CR-03", "CA-02"],
     {"period": ["2026-07-01", "2027-06-30"], "property": AREA, "units": units(), "tenancies": t, "costs": [
         cost("C2", "GRUNDSTEUER", "Grundsteuer 2026", "620.00", billedFrom="2026-01-01", billedTo="2026-12-31"),
         cost("C16", "GRUNDSTEUER", "Grundsteuer 2027", "650.00", billedFrom="2027-01-01", billedTo="2027-12-31"),
         cost("C1", "WASSERVERSORGUNG", "Wasser", "1200.00")]})
case("rc33", "Kürzerer Zeitraum (9 Monate): CO2-Ausstoß auf ein Jahr hochgerechnet", ["CA-06", "BR-01"],
     {"period": ["2027-01-01", "2027-09-30"], "property": gas(), "units": units(), "tenancies": full_year(heat=("100.00", "75.00", "120.00")),
      "costs": [GRUND], "heating": HEATING_3, "co2": {"co2Cost": "300.00", "emissionsKg": "4000"}})
t = [ten("T1", "W1", occupants=2), ten("T2", "W2", start="2027-04-01", occupants=2), ten("T3", "W3", occupants=3)]
case("rc34", "Personenschlüssel mit Leerstand, Heizkosten ohne Messdienst", ["CA-01", "CA-03", "BR-06"],
     {"period": P2027, "property": AREA, "units": units(), "tenancies": t, "costs": [
         MUELL, cost("C10", "BELEUCHTUNG", "Allgemeinstrom", "365.00", key={"type": "UNITS"}),
         cost("C17", "HEIZUNG", "Heizöl", "2940.00")]},
     warnings=["HEATING_NOT_BY_CONSUMPTION", "PREPAYMENTS_MISSING"])
