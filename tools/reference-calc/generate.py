"""Writes NELA's reference cases: JSON for the engine's ReferenceCaseTest, and a spreadsheet that
checks every result line with a formula.

    python tools/reference-calc/generate.py

Outputs:
  backend/nela-calc/src/test/resources/reference-cases/rcNN.json
  docs/legal/reference-cases.xlsx
"""

import json
import os
import sys
import zipfile
from xml.sax.saxutils import escape

sys.path.insert(0, os.path.dirname(__file__))
from cases import cases  # noqa: E402
from refcalc import calculate  # noqa: E402

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
CASES_DIR = os.path.join(ROOT, "backend", "nela-calc", "src", "test", "resources", "reference-cases")
SHEET = os.path.join(ROOT, "docs", "legal", "reference-cases.xlsx")


def main():
    os.makedirs(CASES_DIR, exist_ok=True)
    rows = []
    for c in cases:
        expected, lines = calculate(c)
        manual = c["manual"]
        out = {
            "id": c["id"],
            "title": c["title"],
            "requirements": c["requirements"],
            "rules": c["rules"],
            "input": c["input"],
            "expected": {"noBlockers": manual["noBlockers"], "warnings": manual["warnings"], **{k: v for k, v in manual.items() if k == "trace"},
                         **expected},
            "source": "Expected values computed by tools/reference-calc/refcalc.py (exact fractions, independent of nela-calc).",
        }
        if "note" in c:
            out["note"] = c["note"]
        with open(os.path.join(CASES_DIR, c["id"] + ".json"), "w", encoding="utf-8", newline="\n") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
            f.write("\n")
        rows += [(c["id"],) + line for line in lines]
    write_xlsx(rows)
    print(f"{len(cases)} cases, {len(rows)} spreadsheet lines")


def write_xlsx(rows):
    """A minimal .xlsx (Office Open XML) without third-party libraries; formulas are evaluated on open."""
    header = ["Fall", "Partei", "Posten", "Betrag (€)", "Zähler", "Nenner", "Berechnet =RUNDEN(Betrag×Zähler/Nenner;2)", "Erwartet (Engine-Testfall)", "Stimmt"]
    cells = []

    def text(ref, value):
        return f'<c r="{ref}" t="inlineStr"><is><t>{escape(str(value))}</t></is></c>'

    def number(ref, value):
        return f'<c r="{ref}"><v>{value}</v></c>'

    def formula(ref, f):
        return f"<c r=\"{ref}\"><f>{escape(f)}</f></c>"

    cells.append("<row r=\"1\">" + "".join(text(f"{chr(65 + i)}1", h) for i, h in enumerate(header)) + "</row>")
    for i, (case_id, party, item, amount, numerator, denominator, expected) in enumerate(rows, start=2):
        amount_text = f"{amount.numerator / amount.denominator:.4f}" if amount.denominator != 1 else str(amount.numerator)
        cells.append(
            f'<row r="{i}">' + text(f"A{i}", case_id) + text(f"B{i}", party) + text(f"C{i}", item) + number(f"D{i}", amount_text)
            + number(f"E{i}", exact(numerator)) + number(f"F{i}", exact(denominator))
            + formula(f"G{i}", f"ROUND(D{i}*E{i}/F{i},2)") + number(f"H{i}", f"{expected.numerator / expected.denominator:.2f}")
            + formula(f"I{i}", f'IF(ABS(G{i}-H{i})<0.001,"ja","NEIN")') + "</row>"
        )
    sheet = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
             '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
             '<cols><col min="1" max="3" width="22" customWidth="1"/><col min="4" max="9" width="18" customWidth="1"/></cols>'
             "<sheetData>" + "".join(cells) + "</sheetData></worksheet>")
    files = {
        "[Content_Types].xml": '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
        '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>'
        "</Types>",
        "_rels/.rels": '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>'
        "</Relationships>",
        "xl/workbook.xml": '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        '<sheets><sheet name="Referenzfaelle" sheetId="1" r:id="rId1"/></sheets><calcPr fullCalcOnLoad="1"/></workbook>',
        "xl/_rels/workbook.xml.rels": '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>'
        "</Relationships>",
        "xl/worksheets/sheet1.xml": sheet,
    }
    os.makedirs(os.path.dirname(SHEET), exist_ok=True)
    fixed = (2026, 11, 30, 0, 0, 0)  # fixed timestamps: the file only changes when its content does
    with zipfile.ZipFile(SHEET, "w", zipfile.ZIP_DEFLATED) as z:
        for name, content in files.items():
            z.writestr(zipfile.ZipInfo(name, date_time=fixed), content)


def exact(x):
    """Integers stay exact; other values get 12 significant decimals (enough for =ROUND to cents)."""
    from fractions import Fraction
    x = Fraction(x)
    return str(x.numerator) if x.denominator == 1 else f"{x.numerator / x.denominator:.12f}"


if __name__ == "__main__":
    main()
