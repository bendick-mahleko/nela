# NELA – Prüfung der Rechenregeln (Regelwerk 2028)

Stand: 01.12.2026 · Status: **Entwurf zur Prüfung durch einen Fachanwalt für Mietrecht** (Freigabe vor der Saison 2029, spätestens Oktober 2028)

Das Regelwerk 2028 gilt für Abrechnungszeiträume, die 2028 enden. Es übernimmt alle Regeln des Regelwerks 2027 (siehe `regelwerk-pruefung-2027.md`) unverändert und ergänzt drei Dinge. Wir bitten Sie, diese drei Ergänzungen zu prüfen, die offenen Fragen in Abschnitt 4 zu beantworten und die Referenzfälle rc35 bis rc45 stichprobenartig nachzurechnen (`reference-cases.xlsx`, Fälle rc35–rc45; jede Ergebniszeile ist eine Zeile der Tabelle).

**Wichtig:** Die Parameter der hälftigen CO2-Teilung (BR-08) sind **vorläufig**. Sie beruhen auf unserem Verständnis der Änderung vom 23.07.2026 und werden nach Ihrer Antwort auf `frage-co2-5050.md` angepasst. Eine Änderung führt zu einer neuen Regelwerksversion (2028.2.0); bis dahin erstellte Abrechnungen behalten ihre Regeln.

## 1. Zähler und Zählerstände (PT-05)

| Regel | Umsetzung in NELA |
| --- | --- |
| Verbrauch nach Zählerständen | Der Vermieter erfasst Zähler je Wohnung (Kaltwasser, Warmwasser, Wärme, Heizkostenverteiler, Strom, Gas) und die Stände zu Beginn, beim Mieterwechsel und am Ende des Zeitraums. Ein Stand vom letzten Tag vor dem Stichtag oder vom Stichtag selbst zählt (31.12. oder 01.01.). |
| Verbrauch je Mieter | Differenz der Stände über die Tage des Mietverhältnisses; Verbrauch im Leerstand trägt der Vermieter. Mehrere Zähler einer Wohnung werden addiert. |
| Fehlender Stand beim Mieterwechsel | Der Verbrauch zwischen den vorhandenen Ständen wird nach Tagen aufgeteilt, mit Hinweis. ⚖ Bitte bestätigen, dass dies für Wasser und Strom zulässig ist (bei Heizung regelt § 9b HeizkostenV die Gradtagzahlen). |
| Fehlender Stand am Anfang oder Ende, fallender Stand | Blockiert den Abschluss; der Zähler zählt bis zur Korrektur mit 0. |
| Verteilerschlüssel „Verbrauch laut Zähler“ | Neu im Regelwerk 2028; in den Regelwerken 2026 und 2027 nicht wählbar. Die Abrechnung zeigt je Mieter den Verbrauch, den Gesamtverbrauch und den Anteil. |

## 2. Heizkostenverteilung ohne Messdienst (CA-05)

Für kleine Häuser, in denen der Vermieter die Zähler selbst abliest. Hat ein Messdienst abgerechnet, gelten weiterhin dessen Ergebnisse.

| Regel | Umsetzung in NELA | Quelle |
| --- | --- | --- |
| Heizkosten 50 bis 70 % nach Verbrauch, Rest nach Wohnfläche | Der Vermieter wählt den Anteil (Voreinstellung 70 %); Verbrauch aus Wärmezählern oder Heizkostenverteilern, Wohnfläche taggenau. Außerhalb von 50–70 % blockiert NELA den Abschluss. | § 7 Abs. 1 HeizkostenV |
| Warmwasserkosten 50 bis 70 % nach Verbrauch, Rest nach Wohnfläche | ebenso, Verbrauch aus den Warmwasserzählern | § 8 Abs. 1 HeizkostenV |
| Anteil Warmwasser an einer gemeinsamen Anlage | (a) gemessen mit einem Wärmezähler; (b) Q = 2,5 kWh/(m³·K) × V × (tw − 10 °C), V = Warmwassermenge, tw = Warmwassertemperatur; (c) Q = 32 kWh/m² × Wohnfläche (bei Zeiträumen ≠ 12 Monate taggenau). Anteil = Q / Energie des Brennstoffs (Heizwert). | § 9 Abs. 2 HeizkostenV |
| Energie des Brennstoffs | kWh laut Rechnung (Heizwert) oder kWh nach Brennwert ÷ 1,11, oder Menge × Heizwert: Heizöl 10 kWh/l, Erdgas 10 kWh/m³, Flüssiggas 13 kWh/kg, Kohle 8 kWh/kg, Holzpellets 5 kWh/kg | § 9 Abs. 3 HeizkostenV ⚖ |
| Kein Verbrauch abgelesen | Verteilung vollständig nach Wohnfläche, Blocker und Hinweis auf das Kürzungsrecht von 15 % | § 12 HeizkostenV |
| Lohnanteile in den Heizkosten (§ 35a EStG) | Im Verhältnis des Anteils des Mieters an den gesamten Heiz- und Warmwasserkosten | § 35a EStG |

## 3. Hälftige CO2-Teilung (BR-08) – vorläufig

| Regel | Vorläufige Umsetzung |
| --- | --- |
| Erfasste Anlagen | Gas-, Öl- und Flüssiggasheizungen, eingebaut **am oder nach dem 23.07.2026** (Einbaudatum aus den Objektdaten) |
| Anteil | Vermieter 50 %, Mieter 50 % der CO2-Kosten |
| Beginn | für Kosten ab dem 01.01.2028 |
| Zeiträume über den 01.01.2028 | taggenau: Stufenmodell für die Tage bis 31.12.2027, hälftige Teilung ab 01.01.2028 (z. B. 01.07.2027–30.06.2028: 184 Tage Stufenmodell, 182 Tage hälftig) |
| Fehlendes Einbaudatum | Stufenmodell mit Hinweis an den Vermieter |
| Andere Anlagen | Stufenmodell wie 2027 |

## 4. Offene Fragen

1. **BR-08:** Fragen 1 bis 6 in `frage-co2-5050.md`; insbesondere das maßgebliche Datum (Einbau, Inbetriebnahme, Vertrag) und der Stichtag.
2. **Fehlende Zwischenablesung bei Wasser und Strom:** Ist die Aufteilung nach Tagen zulässig, oder muss ein anderer Maßstab gelten?
3. **§ 9 Abs. 3 HeizkostenV:** Bitte die Heizwerte und den Faktor 1,11 (Brennwert → Heizwert) bestätigen oder korrigieren.
4. **Warmwasseranteil nach Wohnfläche bei kürzeren Zeiträumen:** Ist die taggenaue Umrechnung der 32 kWh/m² richtig?

## 5. Referenzfälle

| Fall | Inhalt |
| --- | --- |
| rc35 | Wasser nach Zählerständen, zwei Zähler in einer Wohnung |
| rc36 | Zählerstände beim Mieterwechsel, eine Zwischenablesung fehlt, Leerstand am Jahresanfang |
| rc37 | Gas-Zentralheizung mit Warmwasser, Wärmemenge gemessen, 70/50, mit CO2 und Lohnanteil |
| rc38 | Öl, Heizkostenverteiler, Warmwasser nach Volumen, Mieterwechsel und Leerstand |
| rc39 | Warmwasseranteil nach Wohnfläche, getrennte Warmwasserkosten |
| rc40 | hälftige CO2-Teilung, Gasheizung von 2027 |
| rc41 | Zeitraum Juli 2027 bis Juni 2028, taggenau |
| rc42 | Gasheizung vor der Änderung eingebaut: Stufenmodell |
| rc43 | fehlender Zählerstand am Jahresende (Blocker) |
| rc44 | Verbrauchsanteil 80 % (unzulässig, gerechnet mit 70 %) |
| rc45 | fehlendes Einbaudatum (Hinweis, Stufenmodell) |

Die erwarteten Werte berechnet ein zweites, unabhängiges Programm (`tools/reference-calc`); die Tabelle zeigt jede Zeile als Formel zum Nachrechnen.
