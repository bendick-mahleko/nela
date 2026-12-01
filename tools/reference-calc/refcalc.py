"""Independent reference calculator for NELA's reference cases.

A second implementation of the statement calculation, written in Python with exact fractions,
separately from the Kotlin engine (nela-calc). It follows the conventions of ADR 0005 and the
legal rules as transcribed here from the law, not from the engine's JSON tables, so that a wrong
table value or a wrong formula in the engine shows up as a mismatch in ReferenceCaseTest.

Every result line is also written as (amount, numerator, denominator) so a spreadsheet can check
it with =ROUND(amount * numerator / denominator, 2).
"""

from datetime import date, timedelta
from decimal import Decimal
from fractions import Fraction as F

# --- Law, transcribed independently -------------------------------------------------------------

# § 1 Abs. 2 BetrKV: never passable. Cable TV (bulk contract): not passable after 30 Jun 2024 (TKG).
NOT_PASSABLE = {"INSTANDHALTUNG", "VERWALTUNG", "BANKGEBUEHREN", "RUECKLAGE", "ABSCHREIBUNG"}
CABLE_TV_LAST_DAY = date(2024, 6, 30)
HEATING_CATEGORIES = {"HEIZUNG", "WARMWASSER", "HEIZUNG_UND_WARMWASSER"}

# CO2KostAufG, Anlage (Wohngebäude): (from kg/m²/a inclusive, to exclusive, landlord share)
CO2_STEPS = [
    (0, 12, F(0)), (12, 17, F(10, 100)), (17, 22, F(20, 100)), (22, 27, F(30, 100)), (27, 32, F(40, 100)),
    (32, 37, F(50, 100)), (37, 42, F(60, 100)), (42, 47, F(70, 100)), (47, 52, F(80, 100)), (52, None, F(95, 100)),
]
CO2_PRICED = {"ERDGAS", "HEIZOEL", "FLUESSIGGAS", "FERNWAERME", "KOHLE"}

# VDI 2067 degree days in per mille per month (June to August together 40), for § 9b HeizkostenV.
DEGREE_DAYS = [F(170), F(150), F(130), F(80), F(40), F(40, 3), F(40, 3), F(40, 3), F(30), F(80), F(120), F(160)]

# HeizkostenV (CA-05), typed in from the regulation:
# § 7 Abs. 1 / § 8 Abs. 1: 50 to 70 % by consumption, the rest by living area.
# § 9 Abs. 2: Q = 2,5 kWh/(m³·K) × V × (tw − 10 °C); without volume Q = 32 kWh/m² × living area (per year).
# § 9 Abs. 3: net calorific values Heizöl 10 kWh/l, Erdgas 10 kWh/m³, Flüssiggas 13 kWh/kg; gross ÷ 1,11 = net.
HKV_MIN, HKV_MAX = F(50), F(70)
HKV_FACTOR, HKV_BASE_TEMP, HKV_AREA_KWH = F(5, 2), F(10), F(32)
HKV_NET_VALUE = {"HEIZOEL": F(10), "ERDGAS": F(10), "FLUESSIGGAS": F(13)}
HKV_GROSS_TO_NET = F(111, 100)

# CO2KostAufG as amended on 23 Jul 2026 (BR-08): half and half for gas, oil and LPG heating installed
# on or after the amendment, from 1 Jan 2028; periods across that day by days. PROVISIONAL until the
# lawyer answers docs/legal/frage-co2-5050.md (questions 1, 3, 4).
HALF_FROM = date(2028, 1, 1)
HALF_INSTALLED_FROM = date(2026, 7, 23)
HALF_SOURCES = {"ERDGAS", "HEIZOEL", "FLUESSIGGAS"}

RULES = {
    # rule set id: (uses CO2 steps, splits heating by degree days, meters + HeizkostenV split + half CO2 split)
    "2026": (True, True, False),
    "2027": (True, True, False),
    "2028": (True, True, True),
    "test": (False, False, True),
}


# --- Helpers --------------------------------------------------------------------------------------

def d(text):
    return date.fromisoformat(text)


def half_up(x, places):
    """Round a Fraction half away from zero (BigDecimal HALF_UP)."""
    x = F(x)
    scale = 10 ** places
    n = abs(x) * scale
    q = n.numerator // n.denominator
    if (n - q) * 2 >= 1:
        q += 1
    return (q if x >= 0 else -q) / F(scale)


def cents(x):
    return half_up(x, 2)


def days(a, b):
    return (b - a).days + 1


def intersect(a, b):
    s, e = max(a[0], b[0]), min(a[1], b[1])
    return (s, e) if s <= e else None


def month_slices(r):
    s, e = r
    out = []
    while s <= e:
        nxt = date(s.year + (s.month == 12), s.month % 12 + 1, 1)
        end = min(nxt - timedelta(days=1), e)
        out.append((s, end))
        s = end + timedelta(days=1)
    return out


def month_length(day):
    nxt = date(day.year + (day.month == 12), day.month % 12 + 1, 1)
    return (nxt - date(day.year, day.month, 1)).days


def dec(text):
    return F(Decimal(text)) if text is not None else None


def money(x):
    return f"{Decimal(x.numerator) / Decimal(x.denominator):.2f}"


# --- Calculation ----------------------------------------------------------------------------------

def calculate(case):
    inp = case["input"]
    co2_rules, degree_days, stage13 = RULES[case.get("rules", "2027")]
    period = (d(inp["period"][0]), d(inp["period"][1]))
    pdays = days(*period)
    units = {u["id"]: u for u in inp["units"]}
    area_total = dec(inp["property"]["totalLivingArea"])
    lines_out = []  # spreadsheet rows: (party, item, amount, numerator, denominator, expected)

    # Occupancy timeline: tenancies sorted by start and id per unit, overlaps clipped, gaps = vacancy.
    parties = []  # dicts: kind, unit, tenancy, ranges, days
    for uid in sorted(units):
        free = period[0]
        occupied = []
        tens = sorted((t for t in inp["tenancies"] if t["unit"] == uid), key=lambda t: (t["start"], t["id"]))
        for t in tens:
            start = max(d(t["start"]), free)
            end = d(t["end"]) if t.get("end") else period[1]
            r = intersect((start, end), period) if start <= end else None
            if r:
                occupied.append(r)
                parties.append({"kind": "T", "unit": uid, "t": t, "ranges": [r], "days": days(*r)})
                free = r[1] + timedelta(days=1)
        gaps, cursor = [], period[0]
        for r in occupied:
            if r[0] > cursor:
                gaps.append((cursor, r[0] - timedelta(days=1)))
            cursor = max(cursor, r[1] + timedelta(days=1))
        if cursor <= period[1]:
            gaps.append((cursor, period[1]))
        if gaps:
            parties.append({"kind": "V", "unit": uid, "t": None, "ranges": gaps, "days": sum(days(*g) for g in gaps)})
    tparties = [p for p in parties if p["kind"] == "T"]
    vparties = [p for p in parties if p["kind"] == "V"]
    ordered = tparties + vparties

    stm = {p["t"]["id"]: {"lines": {}, "labour": {}, "h": F(0), "w": F(0), "relief": F(0)} for p in tparties}
    ll = {"total": F(0), "vac": F(0), "np": F(0), "na": F(0), "un": F(0), "co2": F(0)}
    heating_input = inp.get("heating")
    split = inp.get("heatingCostSplit") if stage13 and not heating_input else None
    pool = []  # (cost, passable, labour) of heating costs for the HeizkostenV split
    meters = inp.get("meters", [])

    def pname(p):
        return p["t"]["id"] if p["kind"] == "T" else "vacancy:" + p["unit"]

    def reading(m, boundary):
        by_date = {d(r[0]): dec(r[1]) for r in m["readings"]}
        for day in (boundary - timedelta(days=1), boundary):
            if day in by_date:
                return day, by_date[day]
        return None

    meter_cache = {}

    def unit_consumption(mtype):
        """PT-05: consumption per party from the unit meters of mtype, 4 decimals."""
        if mtype in meter_cache:
            return meter_cache[mtype]
        out = {}
        for uid in sorted(units):
            slices = sorted(((p, r) for p in ordered if p["unit"] == uid for r in p["ranges"]), key=lambda x: x[1][0])
            if not slices:
                continue
            totals = {pname(p): F(0) for p, _ in slices}
            for m in sorted((m for m in meters if m.get("unit") == uid and m["type"] == mtype), key=lambda m: m["id"]):
                bounds = [period[0]] + [r[0] for _, r in slices[1:]] + [period[1] + timedelta(days=1)]
                values = [reading(m, b) for b in bounds]
                if values[0] is None or values[-1] is None:
                    continue  # blocker METER_READING_MISSING: the meter counts nothing
                avail = [i for i, v in enumerate(values) if v is not None]
                for a, b in zip(avail, avail[1:]):
                    diff = values[b][1] - values[a][1]
                    if diff < 0:
                        diff = F(0)  # blocker METER_READING_DECREASING
                    seg = slices[a:b]
                    seg_days = sum(days(*r) for _, r in seg)
                    for p, r in seg:
                        totals[pname(p)] += diff * days(*r) / seg_days
            for k, v in totals.items():
                out[k] = half_up(v, 4)
        meter_cache[mtype] = out
        return out

    def building_consumption(mtype):
        ms = [m for m in meters if m.get("unit") is None and m["type"] == mtype]
        if not ms:
            return None
        total = F(0)
        for m in ms:
            a, b = reading(m, period[0]), reading(m, period[1] + timedelta(days=1))
            if a and b:
                total += max(b[1] - a[1], F(0))
        return total

    for c in sorted(inp["costs"], key=lambda c: c["id"]):
        amount = dec(c["amount"])
        passable = dec(c.get("passable", c["amount"]))
        labour = dec(c.get("labour", "0"))
        rng = period
        if c.get("billedFrom") and c.get("billedTo"):
            billing = (d(c["billedFrom"]), d(c["billedTo"]))
            ov = intersect(billing, period)
            bd = days(*billing)
            if ov is None:
                continue
            od = days(*ov)
            rng = ov
            amount, passable, labour = (half_up(x * od / bd, 4) for x in (amount, passable, labour))
        ll["total"] += cents(amount)
        cat = c["category"]
        not_passable = cat in NOT_PASSABLE or (cat == "KABELFERNSEHEN" and rng[1] > CABLE_TV_LAST_DAY)
        if not_passable:
            ll["np"] += cents(amount)
            continue
        ll["np"] += cents(amount - passable)
        key = c.get("key")
        if split and cat in HEATING_CATEGORIES:
            pool.append((c, passable, labour))
            continue
        if (cat in HEATING_CATEGORIES and heating_input) or key is None:
            ll["un"] += cents(passable)
            continue
        ktype = key["type"]
        units_of = {}
        for idx, p in enumerate(ordered):
            unit = units[p["unit"]]
            if ktype == "CONSUMPTION":
                name = p["t"]["id"] if p["kind"] == "T" else "vacancy:" + p["unit"]
                units_of[idx] = (dec(key["values"].get(name, "0")), False)
                continue
            if ktype == "METER":
                units_of[idx] = (unit_consumption(key["meterType"]).get(pname(p), F(0)), False)
                continue
            if ktype == "LIVING_AREA":
                v = dec(unit["livingArea"])
            elif ktype == "UNITS":
                v = F(1)
            elif ktype == "OWNERSHIP_SHARE":
                v = dec(unit.get("ownershipShare", "0"))
            elif ktype == "CUSTOM":
                v = dec(unit.get("customKeys", {}).get(key["name"], "0"))
            elif ktype == "OCCUPANTS":
                if p["kind"] == "T":
                    v = F(p["t"].get("occupants") or unit.get("occupants", 1))
                else:
                    v = F(1)  # vacant unit counts one person (ADR 0005)
            units_of[idx] = (v * p["days"], v == 0)
        total_units = sum(u for u, _ in units_of.values())
        if total_units == 0:
            ll["un"] += cents(passable)
            continue
        for idx, p in enumerate(ordered):
            u, zero_static = units_of[idx]
            share = cents(passable * u / total_units)
            party = p["t"]["id"] if p["kind"] == "T" else "Leerstand " + p["unit"]
            lines_out.append((party, c["id"], passable, u, total_units, share))
            if p["kind"] == "V":
                ll["vac"] += share
                continue
            if zero_static:
                continue
            t = p["t"]
            if cat in set(t.get("notAgreed", [])):
                ll["na"] += share
                continue
            stm[t["id"]]["lines"][c["id"]] = share
            if labour > 0 and c.get("labourType"):
                lab = cents(labour * u / total_units)
                stm[t["id"]]["labour"][c["id"]] = lab
                lines_out.append((t["id"], c["id"] + " Lohnanteil", labour, u, total_units, lab))

    # Heating: imported results (CA-04), § 9b HeizkostenV at a tenant change without reading.
    vac_heating = F(0)
    if heating_input:
        def weight(ranges):
            return sum(DEGREE_DAYS[s[0].month - 1] * F(days(*s), month_length(s[0])) for r in ranges for s in month_slices(r))

        for r in sorted(heating_input["results"], key=lambda r: (r["unit"], r.get("tenancy") or "")):
            h, w = cents(dec(r["heating"])), cents(dec(r.get("hotWater", "0")))
            ll["total"] += h + w
            unit_parties = [p for p in ordered if p["unit"] == r["unit"]]
            if r.get("tenancy"):
                named = [p for p in tparties if p["t"]["id"] == r["tenancy"] and p["unit"] == r["unit"]]
                if named:
                    stm[r["tenancy"]]["h"] += h
                    stm[r["tenancy"]]["w"] += w
                else:
                    ll["un"] += h + w
                continue
            if not unit_parties:
                ll["un"] += h + w
                continue
            for p in unit_parties:
                if degree_days:
                    share = weight(p["ranges"]) / weight([period])
                else:
                    share = F(p["days"], pdays)
                hp = cents(dec(r["heating"]) * share)
                wp = cents(dec(r.get("hotWater", "0")) * F(p["days"], pdays))
                party = p["t"]["id"] if p["kind"] == "T" else "Leerstand " + p["unit"]
                lines_out.append((party, "Heizung " + r["unit"], dec(r["heating"]), share.numerator, share.denominator, hp))
                lines_out.append((party, "Warmwasser " + r["unit"], dec(r.get("hotWater", "0")), p["days"], pdays, wp))
                if p["kind"] == "T":
                    stm[p["t"]["id"]]["h"] += hp
                    stm[p["t"]["id"]]["w"] += wp
                else:
                    ll["vac"] += hp + wp
                    vac_heating += hp + wp

    # HeizkostenV split (CA-05) for buildings without a metering service.
    if split and pool:
        def clamp(x):
            return min(max(dec(x), HKV_MIN), HKV_MAX)

        ph, pw = clamp(split["heating"]), clamp(split["hotWater"])
        by_cat = {k: sum((pa for c, pa, _ in pool if c["category"] == k), F(0)) for k in HEATING_CATEGORIES}
        combined = by_cat["HEIZUNG_UND_WARMWASSER"]
        hot_from_combined = F(0)
        if combined > 0:
            method, share = split.get("hotWaterMethod"), F(0)
            tw = split.get("hotWaterTemperature")
            if method and not (method == "VOLUME" and tw is None):
                if method == "MEASURED":
                    q = building_consumption("HOT_WATER_HEAT") or F(0)
                elif method == "VOLUME":
                    v = building_consumption("HOT_WATER")
                    if v is None:
                        v = sum(unit_consumption("HOT_WATER").values(), F(0))
                    q = HKV_FACTOR * v * (dec(tw) - HKV_BASE_TEMP)
                else:
                    twelve = period[0].replace(year=period[0].year + 1) - timedelta(days=1) == period[1]
                    q = HKV_AREA_KWH * area_total * (1 if twelve else F(pdays, 365))
                qty, unit = split.get("fuelQuantity"), split.get("fuelUnit")
                energy = None
                if qty is not None and unit == "KWH_NET":
                    energy = dec(qty)
                elif qty is not None and unit == "KWH_GROSS":
                    energy = dec(qty) / HKV_GROSS_TO_NET
                elif qty is not None and unit == "SOURCE_UNIT" and inp["property"].get("energySource") in HKV_NET_VALUE:
                    energy = dec(qty) * HKV_NET_VALUE[inp["property"]["energySource"]]
                if energy and energy > 0:
                    share = min(q / energy, F(1))
            hot_from_combined = half_up(combined * share, 4)
        H = by_cat["HEIZUNG"] + combined - hot_from_combined
        W = by_cat["WARMWASSER"] + hot_from_combined

        def fractions(total, percent, mtype):
            cons = unit_consumption(mtype) if total > 0 else {}
            ctot = sum((cons.get(pname(p), F(0)) for p in ordered), F(0))
            atot = sum((dec(units[p["unit"]]["livingArea"]) * p["days"] for p in ordered), F(0))
            p_ = percent / 100 if (total == 0 or ctot > 0) else F(0)
            return {pname(p): (p_ * cons.get(pname(p), F(0)) / ctot if ctot > 0 else F(0))
                    + (1 - p_) * dec(units[p["unit"]]["livingArea"]) * p["days"] / atot for p in ordered}

        fh, fw = fractions(H, ph, split.get("heatingMeterType", "HEAT")), fractions(W, pw, "HOT_WATER")
        for p in ordered:
            n = pname(p)
            hp, wp = cents(H * fh[n]), cents(W * fw[n])
            party = p["t"]["id"] if p["kind"] == "T" else "Leerstand " + p["unit"]
            lines_out.append((party, "Heizung (HeizkostenV)", H, fh[n].numerator, fh[n].denominator, hp))
            lines_out.append((party, "Warmwasser (HeizkostenV)", W, fw[n].numerator, fw[n].denominator, wp))
            if p["kind"] == "T":
                s = stm[p["t"]["id"]]
                s["h"] += hp
                s["w"] += wp
                if H + W > 0:
                    frac = (H * fh[n] + W * fw[n]) / (H + W)
                    for c, _, lab in pool:
                        if lab > 0 and c.get("labourType"):
                            s["labour"][c["id"]] = cents(lab * frac)
            else:
                ll["vac"] += hp + wp
                vac_heating += hp + wp

    # CO2 split (CA-06): 10-step model on kg/m²/a, landlord part relieves tenants by heating costs.
    co2_info = None
    co2 = inp.get("co2")
    area = area_total
    if co2_rules and co2 and area > 0:
        heat_total = vac_heating + sum(s["h"] + s["w"] for s in stm.values())
        if heat_total > 0:
            twelve = period[0].replace(year=period[0].year + 1) - timedelta(days=1) == period[1]
            kg = dec(co2["emissionsKg"]) * (1 if twelve else F(365, pdays)) / area
            step = next(i + 1 for i, (lo, hi, _) in enumerate(CO2_STEPS) if kg >= lo and (hi is None or kg < hi))
            frac = CO2_STEPS[step - 1][2]
            installed = inp["property"].get("heatingInstalledOn")
            if (stage13 and case.get("rules") == "2028" and inp["property"].get("energySource") in HALF_SOURCES
                    and installed and d(installed) >= HALF_INSTALLED_FROM and period[1] >= HALF_FROM):
                half_days = days(max(period[0], HALF_FROM), period[1])
                step_days = pdays - half_days
                if step_days == 0:
                    frac, step = F(1, 2), None  # no step model in this period
                else:
                    frac = half_up((frac * step_days + F(1, 2) * half_days) / pdays, 10)
            landlord_part = dec(co2["co2Cost"]) * frac
            co2_info = (step, frac, kg)
            for tid in sorted(stm):
                s = stm[tid]
                if s["h"] + s["w"] == 0:
                    s["relief"] = F(0)
                    continue
                s["relief"] = cents(landlord_part * (s["h"] + s["w"]) / heat_total)
                ll["co2"] += s["relief"]
                lines_out.append((tid, "CO2-Entlastung", landlord_part, s["h"] + s["w"], heat_total, s["relief"]))

    # Statements: prepayments (CR-06), balance (CA-07), suggestion (CA-08).
    opts = inp.get("suggestion", {})
    surcharge = min(max(dec(opts.get("surchargePercent", "0")), F(0)), F(10))
    step_amount = dec(opts.get("roundTo", "1"))
    statements = {}
    for p in tparties:
        t = p["t"]
        s = stm[t["id"]]
        r = p["ranges"][0]
        operating = sum(s["lines"].values(), F(0))
        heating_total = s["h"] + s["w"]
        heating_costs = heating_total - s["relief"]
        total = operating + heating_costs
        entries = sorted(t.get("prepayments", []), key=lambda e: e["from"])
        op_sum, heat_sum = F(0), F(0)
        for sl in month_slices(r):
            ml = month_length(sl[0])
            for i, e in enumerate(entries):
                valid_to = d(entries[i + 1]["from"]) - timedelta(days=1) if i + 1 < len(entries) else sl[1]
                v = intersect((d(e["from"]), valid_to), sl) if d(e["from"]) <= valid_to else None
                if v:
                    op_sum += dec(e["operating"]) * days(*v) / ml
                    heat_sum += dec(e.get("heating", "0")) * days(*v) / ml
        prepaid = cents(op_sum) + cents(heat_sum)
        out = {
            "days": p["days"],
            "lines": {k: money(v) for k, v in sorted(s["lines"].items())},
            "total": money(total),
            "prepayments": money(prepaid),
            "balance": money(total - prepaid),
        }
        if s["labour"]:
            out["labour"] = {k: money(v) for k, v in sorted(s["labour"].items())}
        if heating_total > 0:
            out["heating"] = money(heating_total)
        if co2_info is not None and heating_total > 0:
            out["co2Relief"] = money(s["relief"])
            out["co2Step"] = co2_info[0]
        end = d(t["end"]) if t.get("end") else None
        if end is not None and end <= period[1]:
            out["suggestion"] = None
        else:
            def monthly(cost):
                x = cost * pdays * (100 + surcharge) / (p["days"] * 1200 * step_amount)
                return half_up(x, 0) * step_amount
            current = [e for e in entries if d(e["from"]) <= period[1]]
            current_op = dec(current[-1]["operating"]) if current else F(0)
            out["suggestion"] = {"operating": money(monthly(operating)), "heating": money(monthly(heating_costs)), "currentOperating": money(current_op)}
        statements[t["id"]] = out

    recovered = sum((dec(s["total"]) for s in statements.values()), F(0))
    rounding = ll["total"] - recovered - ll["vac"] - ll["np"] - ll["na"] - ll["un"] - ll["co2"]
    landlord = {
        "totalCosts": money(ll["total"]), "recoveredFromTenants": money(recovered), "vacancy": money(ll["vac"]),
        "nonPassable": money(ll["np"]), "notAgreed": money(ll["na"]), "unallocated": money(ll["un"]),
        "co2": money(ll["co2"]), "roundingDifference": money(rounding),
    }
    return {"statements": statements, "landlord": landlord}, lines_out
