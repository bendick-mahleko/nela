# Prüfung der Vorlagen 2027.1 – Anschreiben, Abrechnung, Übersicht

Stand: 1. Dezember 2026 · Vorlagenversion **2027.1** · Ziel: Freigabe bis **31.08.2027** (Build Plan, Stufe 7)

Diese Unterlage ist für die anwaltliche Prüfung der Texte bestimmt, die NELA in die PDF-Dokumente einer
Betriebskostenabrechnung schreibt. Die Zahlen selbst stammen aus dem geprüften Regelwerk
(`regelwerk-pruefung-2027.md`). Alle Texte stehen in
`backend/nela-api/src/main/resources/de/nela/statements/templates/2027.1.json`; eine geänderte Fassung wird als neue
Vorlagenversion angelegt, eine verwendete Version wird nie geändert.

## Muster

Die Muster werden aus einem Beispielhaus erzeugt (3 Wohnungen, Mieterwechsel mit Leerstand, Heizkosten vom
Messdienst, CO2-Stufenmodell, Hausmeister mit nicht umlagefähigem Anteil und Lohnanteil, Versicherung Juli–Juni):

- `muster/mieter-1.pdf` – Nachzahlung, Mieter ausgezogen (kein Vorauszahlungsblatt), Postanschrift abweichend
- `muster/mieter-2-korrektur.pdf` – Guthaben, korrigierte Abrechnung, mit Vorauszahlungsanpassung und § 35a
- `muster/vermieter.pdf` und `muster/vermieter.csv` – Übersicht für den Vermieter und Zahlen für die Anlage V

Neu erzeugen: `./gradlew :nela-api:test --tests '*StatementPdfTest*'`, die Dateien liegen dann in
`backend/nela-api/build/statement-samples/`.

## Aufbau des Mieterdokuments

1. **Anschreiben** (OD-02): Absender, Anschrift (Zustellanschrift, sonst die Wohnung), Ort und Datum, Betreff,
   Ergebnis (Nachzahlung mit Bankverbindung und Verwendungszweck oder Guthaben), Hinweis auf die
   Vorauszahlungsanpassung, Belegeinsicht, Einwendungsfrist, Gruß, Anlagenverzeichnis.
2. **Abrechnung** (OD-01, BR-09): Zeitraum, Objekt, Wohnung, Mieter, Abrechnungszeitraum des Mieters; je Kostenart
   Gesamtkosten, Verteilerschlüssel, Gesamteinheiten, Einheiten des Mieters, Anteil; Summe Betriebskosten;
   Heiz- und Warmwasserkosten laut Messdienst mit CO2-Entlastung; Gesamtkosten, Vorauszahlungen, Ergebnis; Hinweise.
3. **Aufstellung nach § 35a EStG** (OD-03), wenn Lohnkosten enthalten sind.
4. **Anpassung der Vorauszahlungen** (CA-08), wenn das Mietverhältnis über den Zeitraum hinaus läuft.
5. **Rechenweg** (optional, Einstellung des Vermieters).

Jede Seite nennt Regelwerk, Rechenkern, Vorlage, Fassung und den SHA-256-Prüfwert der festgeschriebenen Abrechnung.

## Fragen

1. **Zahlungsfrist:** „innerhalb von 30 Tagen nach Erhalt“ für Nachzahlungen und Guthaben – angemessen, oder
   lieber ohne Frist bzw. mit konkretem Datum?
2. **Einwendungsfrist:** Ist der Hinweis auf § 556 Abs. 3 Satz 5 BGB so richtig und ausreichend? Muss er überhaupt
   enthalten sein, oder kann er wegen möglicher Missverständnisse entfallen?
3. **Vorauszahlungsanpassung:** Wirkung „ab der nächsten Mietzahlung, die nach Zugang dieses Schreibens fällig
   wird“ – trägt das § 560 Abs. 4 BGB, auch bei einem Zuschlag für erwartete Preissteigerungen (bis 10 %)?
4. **Belegeinsicht:** Genügt „nach vorheriger Terminabsprache bei mir“, oder sollte Kopien-/Fotoversand angeboten
   werden?
5. **E-Mail-Versand:** Erfüllt eine E-Mail mit PDF-Anhang die Textform für die Abrechnung, und was gilt für den
   Nachweis des Zugangs (NELA speichert Versand- und, wenn der Anbieter es meldet, Zustelldatum)?
6. **Korrigierte Abrechnung:** Reicht der Satz „Diese korrigierte Abrechnung ersetzt die Abrechnung vom …“?
7. **Hinweise auf der Abrechnung:** Leerstand und nicht vereinbarte Kosten werden in allgemeiner Form erklärt.
   Ist mehr nötig (z. B. die Leerstandstage)?
8. **Rechenweg-Anhang:** Bedenken, ihn mitzuschicken (Transparenz gegenüber Angreifbarkeit)?
9. **Anrede:** „Guten Tag {Namen}“ statt „Sehr geehrte/r“ – in Ordnung?
10. **CSV für die Anlage V:** Genügt der Hinweis, die steuerliche Zuordnung mit der Steuerberatung zu klären?
