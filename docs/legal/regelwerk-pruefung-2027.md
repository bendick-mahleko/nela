# NELA – Prüfung der Rechenregeln (Regelwerke 2026 und 2027)

Stand: 30.11.2026 · Status: **Entwurf zur Prüfung durch einen Fachanwalt für Mietrecht** (Freigabe geplant bis September 2027)

NELA ist ein Rechenwerkzeug für private Vermieter mit 1 bis 10 Wohnungen. Es erstellt die jährliche Betriebskostenabrechnung je Mieter. NELA gibt keine Rechtsberatung. Damit die Abrechnungen formell und inhaltlich richtig sind, soll jede Rechenregel vor dem Start (2. Januar 2028) von Ihnen freigegeben werden.

Wir bitten Sie um drei Dinge:

1. die Regeln in Abschnitt 1 zu prüfen,
2. die offenen Fragen in Abschnitt 3 zu beantworten (die Frage zur 50:50-Aufteilung nach BR-08 ist dringend, siehe `frage-co2-5050.md`),
3. die Referenzfälle in Abschnitt 4 stichprobenartig nachzurechnen und freizugeben.

## 1. Regeln, wie NELA sie umsetzt

| Nr. | Regel | Umsetzung in NELA | Quelle |
| --- | --- | --- | --- |
| BR-01 | Abrechnungszeitraum höchstens 12 Monate; Zugang beim Mieter bis zum Ablauf des 12. Monats nach Ende des Zeitraums | Längere Zeiträume blockieren den Abschluss. Fälligkeit: Endet der Zeitraum am Monatsletzten, ist der letzte Tag des 12. Folgemonats maßgeblich (31.12.2027 → 31.12.2028), sonst derselbe Kalendertag ein Jahr später. Maßgeblich ist der Zugang; NELA protokolliert das Versanddatum. | § 556 Abs. 3 BGB |
| BR-02 | Einwendungsfrist des Mieters | 12 Monate ab Zugang, nach § 188 Abs. 2 BGB (Zugang 15.03.2028 → 15.03.2029). Wird im Anschreiben genannt. | § 556 Abs. 3 S. 5 BGB |
| BR-03 | Nur Kosten nach § 2 BetrKV, die im Mietvertrag vereinbart sind | Kostenarten 1 bis 17; je Mietverhältnis werden nicht vereinbarte Arten abgewählt und dem Vermieter zugeordnet. „Sonstige Betriebskosten“ erhalten immer den Hinweis, dass sie im Vertrag einzeln genannt sein müssen. | § 2 BetrKV, § 556 Abs. 1 BGB |
| BR-04 | Nicht umlagefähig: Instandhaltung, Verwaltung, Bankgebühren, Rücklagen, Abschreibung; Kabelfernsehen (Sammelvertrag) seit 01.07.2024 | Diese Arten werden immer dem Vermieter zugeordnet, mit Hinweis. Gemischte Rechnungen (z. B. Hauswart mit Reparaturanteil) werden in einen umlagefähigen und einen nicht umlagefähigen Teil getrennt. | § 1 Abs. 2 BetrKV, § 72 TKG |
| BR-05 | Umlageschlüssel Wohnfläche, soweit nichts anderes vereinbart; verbrauchsabhängige Kosten nach Verbrauch | Voreinstellung Wohnfläche; wählbar sind Personen (Personentage), Wohneinheiten, Verbrauch, Miteigentumsanteile, Sonderschlüssel. | § 556a Abs. 1 BGB |
| BR-06 | Heizkosten 50 bis 70 % nach Verbrauch; sonst Kürzungsrecht 15 % | Heizkosten kommen in Version 1 vom Messdienst. Werden Heizkosten ohne Verbrauchserfassung verteilt, erscheint der Hinweis auf das Kürzungsrecht. | §§ 7, 8, 12 HeizkostenV |
| BR-06a | Nutzerwechsel ohne Zwischenablesung | Das Ergebnis des Messdienstes für die Wohnung wird aufgeteilt: Heizung nach Gradtagzahlen (Tabelle unten), Warmwasser zeitanteilig, mit Hinweis. | § 9b Abs. 2 HeizkostenV |
| BR-07 | CO2-Kosten nach dem 10-Stufen-Modell; ohne Ausweis Kürzungsrecht 3 % | kg CO2 je m² Wohnfläche und Jahr = Emissionen laut Brennstoffrechnung / Gesamtwohnfläche; Stufe und Vermieteranteil nach der Tabelle unten. Der Vermieteranteil entlastet die Mieter im Verhältnis ihrer Heiz- und Warmwasserkosten. Fehlen die CO2-Angaben bei einem CO2-bepreisten Energieträger, erscheint der Hinweis auf das Kürzungsrecht. | CO2KostAufG §§ 5–7, Anlage |
| BR-08 | 50:50-Aufteilung für bestimmte neu eingebaute Gas-, Öl- und Flüssiggasheizungen (Änderung vom 23.07.2026) | **Noch nicht umgesetzt.** Gilt erst für Zeiträume ab 01.01.2028, also nicht für die Regelwerke 2026 und 2027. Siehe Frage in `frage-co2-5050.md`. | CO2KostAufG i. d. F. GModG |
| BR-09 | Formelle Wirksamkeit: Gesamtkosten je Position, Umlageschlüssel, Berechnung des Mieteranteils, Abzug der Vorauszahlungen | Jede Abrechnungszeile enthält Gesamtbetrag, Schlüssel, Gesamteinheiten (z. B. 210 m² × 365 Tage), Einheiten des Mieters, Anteil; danach Vorauszahlungen und Saldo. Zu jeder Zahl gibt es eine nachvollziehbare Rechenformel. | BGH-Rechtsprechung |

### Rechenkonventionen

- **Tage:** Anfangs- und Endtag zählen mit; Schaltjahre haben 366 Tage. Mieterwechsel und Leerstand werden taggenau anteilig berechnet (Auszug am 30.04. = 120/365 des Jahresanteils).
- **Leerstand:** Der auf leere Tage entfallende Anteil trägt immer der Vermieter; er wird nicht auf andere Mieter verteilt.
- **Kosten mit abweichendem Zeitraum** (z. B. Versicherung Juli bis Juni) werden taggenau in den Abrechnungszeitraum übernommen.
- **Rundung:** Zwischenwerte mit 4 Nachkommastellen; jede Ergebniszeile wird einmal kaufmännisch auf Cent gerundet. Rundungsdifferenzen erscheinen in der Vermieterübersicht.
- **Vorauszahlungen:** je fälligem Monat innerhalb des Mietverhältnisses; angebrochene Monate taggenau anteilig.
- **Neue Vorauszahlung:** Jahresergebnis / 12, auf Wunsch mit Zuschlag bis 10 %, auf volle Euro gerundet.
- **§ 35a EStG:** Der Lohnanteil haushaltsnaher Dienstleistungen und Handwerkerleistungen wird im gleichen Verhältnis wie die Kosten auf die Mieter verteilt und je Kostenart ausgewiesen.

## 2. Tabellen

Die Tabellen liegen als Dateien im Programm und werden mit dem Regelwerk versioniert. Eine Änderung führt immer zu einem neuen Regelwerk; frühere Abrechnungen behalten ihre Regeln.

**CO2-Stufenmodell (Wohngebäude):**

| Stufe | kg CO2/m²/a | Vermieter | Mieter |
| --- | --- | --- | --- |
| 1 | < 12 | 0 % | 100 % |
| 2 | 12 bis < 17 | 10 % | 90 % |
| 3 | 17 bis < 22 | 20 % | 80 % |
| 4 | 22 bis < 27 | 30 % | 70 % |
| 5 | 27 bis < 32 | 40 % | 60 % |
| 6 | 32 bis < 37 | 50 % | 50 % |
| 7 | 37 bis < 42 | 60 % | 40 % |
| 8 | 42 bis < 47 | 70 % | 30 % |
| 9 | 47 bis < 52 | 80 % | 20 % |
| 10 | ≥ 52 | 95 % | 5 % |

**Gradtagzahlen je Monat (Promille des Jahres, für § 9b HeizkostenV):** Jan 170 · Feb 150 · Mär 130 · Apr 80 · Mai 40 · Jun–Aug zusammen 40 (je 13⅓) · Sep 30 · Okt 80 · Nov 120 · Dez 160. Angebrochene Monate taggenau.

**CO2-bepreiste Energieträger:** Erdgas, Heizöl, Flüssiggas, Fernwärme, Kohle. Nicht bepreist: Holz/Pellets, Wärmepumpe, Strom-Direktheizung.

Die Erklärtexte zu den Kostenarten (für Vermieter beim Erfassen) und alle Hinweistexte stehen in den Dateien `catalogue.json` und `texts.json` des Regelwerks; wir senden sie Ihnen gern als Liste.

## 3. Offene Fragen

| Nr. | Frage | Unsere derzeitige Annahme |
| --- | --- | --- |
| F1 | Welche Heizungsanlagen und welche Kosten erfasst die 50:50-Aufteilung nach der Änderung vom 23.07.2026, ab welchem Abrechnungszeitraum? Wie sind Zeiträume zu behandeln, die über den 01.01.2028 reichen? | Siehe `frage-co2-5050.md`. Bis zur Antwort gibt es kein Regelwerk für Zeiträume, die 2028 enden. |
| F2 | Werden die Stufengrenzen mit dem ungerundeten kg-Wert verglichen? (11,96 kg: Stufe 1 oder, gerundet auf 12,0, Stufe 2?) | Ungerundet: 11,96 kg = Stufe 1. |
| F3 | Bemessungsgrundlage der CO2-Entlastung je Mieter: Heiz- und Warmwasserkosten zusammen oder nur Heizkosten? | Heizung und Warmwasser zusammen. |
| F4 | Bei Zeiträumen von weniger als 12 Monaten: Hochrechnung der Emissionen auf ein Jahr mit × 365 / Tage? | Ja. |
| F5 | Personenschlüssel und Leerstand: Mit wie vielen Personen zählt eine leere Wohnung? | 1 Person; der Anteil trägt der Vermieter. |
| F6 | Fristberechnung BR-01 und BR-02 wie in Abschnitt 1 beschrieben (Monatsende bleibt Monatsende; sonst § 188 Abs. 2 BGB)? | Ja. |
| F7 | Abweichung der Wohnflächen: Ab welcher Differenz zur Gesamtwohnfläche soll NELA den Abschluss sperren? | Hinweis ab 0,01 %, Sperre ab 1 %. |
| F8 | Rundung: einmal je Ergebniszeile auf Cent, ausgehend vom genauen Wert. Einwände? | Keine bekannt. |
| F9 | Genügt der Hinweis „nur umlagefähig, wenn im Mietvertrag einzeln genannt“ bei sonstigen Betriebskosten, oder soll NELA die Umlage sperren, bis der Vermieter die Nennung bestätigt? | Hinweis genügt. |
| F10 | Aufbewahrung: Abrechnungen und Belege 10 Jahre nach Ende des Zeitraums; Stammdaten beendeter Mietverhältnisse 3 Jahre nach der letzten Abrechnung zur Löschung anbieten? | Ja (auch mit dem Steuerberater abzustimmen). |

## 4. Referenzfälle

34 Fälle decken ab: Mieterwechsel (auch zwei in einer Wohnung), Leerstand am Anfang, in der Mitte und am Ende, Schaltjahr, Versicherung über den Jahreswechsel, nicht vereinbarte Kosten, gemischte Rechnungen mit Lohnanteil, nicht umlagefähige Kosten, alle Umlageschlüssel, Vorauszahlungsänderungen, Heizkosten vom Messdienst mit Gradtagzahlen, jede Grenze des CO2-Stufenmodells, einen Zeitraum Juli bis Juni und einen 9-Monats-Zeitraum.

Jeder Fall wird zweimal unabhängig gerechnet: von NELA und von einem getrennt geschriebenen Prüfprogramm mit exakten Brüchen. Beide Ergebnisse stimmen auf den Cent überein. Die Tabelle `reference-cases.xlsx` enthält jede Ergebniszeile mit der Formel `=RUNDEN(Betrag × Zähler / Nenner; 2)` und den Vergleich mit dem erwarteten Wert.

**Bitte geben Sie uns zurück:** Ihre Antworten zu Abschnitt 3, Anmerkungen zu Abschnitt 1 und 2 und die schriftliche Freigabe der Regelwerke 2026 und 2027, der Abrechnungsvorlage und des Anschreibens (die Vorlagen folgen im August 2027).
