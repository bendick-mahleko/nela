# Prüfung: Online-Belegeinsicht für Mieter (Mieterportal)

Stand: 29. Dezember 2026 · Entwurf ADR 0018 · Ziel: Antwort vor Beginn der Umsetzung (Release 2, ab November 2028)

Diese Unterlage ist für die anwaltliche und datenschutzrechtliche Prüfung einer geplanten Funktion bestimmt: Mieter
sollen ihre Betriebskostenabrechnung und die zugehörigen Belege online einsehen können. Gebaut ist noch nichts. Die
Entscheidung über den Weg ist gefallen (Einsichtslink statt Mieterkonten, siehe unten); offen sind die Fragen am Ende.
Die technische Beschreibung steht in `docs/adr/0018-tenant-portal-and-api.md`.

## Heute

- NELA ist ein Werkzeug für Vermieter. Mieter haben keinen Zugang und keine Vertragsbeziehung zu NELA. Der Vermieter
  ist Verantwortlicher für die Mieterdaten, NELA verarbeitet sie in seinem Auftrag (AVV).
- Die Abrechnung wird festgeschrieben und dann je Mieter per E-Mail (PDF), per Post oder persönlich zugestellt; das
  Zustelldatum wird gespeichert. Daraus berechnet NELA die Einwendungsfrist (12 Monate, § 556 Abs. 3 BGB).
- Das Anschreiben sagt zur Belegeinsicht: „Die Rechnungen und Belege zu dieser Abrechnung können Sie nach vorheriger
  Terminabsprache bei mir einsehen.“
- Der Vermieter kann je Mieter ein Belegpaket (ZIP mit den Belegen der Abrechnung und einem Belegverzeichnis)
  herunterladen und weitergeben. Ob und wie er es weitergibt, entscheidet er.

## Geplant: Einsichtslink je Mieterabrechnung

1. **Freigabe durch den Vermieter.** Nach dem Festschreiben gibt der Vermieter die Abrechnung eines Mieters zur
   Online-Einsicht frei. Ohne Freigabe gibt es keinen Zugang.
2. **Zugang ohne Konto.** Der Mieter erhält einen langen, zufälligen Link: in der E-Mail mit der Abrechnung, bei
   Postversand als QR-Code mit einem zusätzlichen sechsstelligen Code im Anschreiben. Mieter legen kein Konto und kein
   Passwort an. Der Link öffnet nur diese eine Abrechnung.
3. **Was der Mieter sieht** (nur lesen):
   - seine eigene Abrechnung als PDF (bei einer Korrektur auch die korrigierte Fassung);
   - die Belege, auf denen seine Abrechnung beruht, mit Belegverzeichnis, zum Ansehen und Herunterladen;
   - das Ende der Einwendungsfrist mit dem Hinweis, dass Einwendungen an den Vermieter zu richten sind.
4. **Nicht sichtbar:** Abrechnungen anderer Mieter, die Übersicht des Vermieters, Mietvertragsdaten, Zählerstände
   über das hinaus, was die Abrechnung selbst enthält.
5. **Belege mit Daten Dritter.** Belege können Angaben zu anderen Mietern enthalten (zum Beispiel eine Liste aller
   Wohnungen vom Messdienst oder eine Rechnung, die einen anderen Mieter nennt). NELA schwärzt nicht automatisch.
   Der Vermieter sieht vor der Freigabe alle Belege und kann einzelne ausblenden; der Mieter sieht dann nur, dass es
   den Beleg gibt, mit dem Hinweis „nur vor Ort einsehbar“.
6. **Dauer.** Der Zugang endet drei Monate nach Ende der Einwendungsfrist, ohne Zustellung 15 Monate nach der
   Freigabe. Der Vermieter kann ihn jederzeit sperren. Die Abrechnung selbst bleibt beim Vermieter gespeichert.
7. **Protokoll.** NELA speichert je Zugang den ersten und letzten Abruftag und die Zahl der Abrufe, keine IP-Adresse
   und keine Geräteangaben. Der Vermieter sieht „geöffnet am …“.
8. **Nicht vorgesehen:** Einwendungen über das Portal (Einwendungen gehen wie bisher an den Vermieter, der sie in NELA
   erfasst), Nachrichten zwischen Mieter und Vermieter, Uploads von Mietern, Zahlungen, eine Schnittstelle (API) für
   Mieter.

Ein möglicher Satz im Anschreiben (neue Vorlagenversion; verwendete Vorlagen werden nie geändert):

> Die Rechnungen und Belege zu dieser Abrechnung können Sie online einsehen: {Link} (Zugangscode {Code}). Der Zugang
> ist bis zum {Datum} freigeschaltet. Nach vorheriger Terminabsprache können Sie die Belege auch bei mir einsehen.

## Unsere Annahme zur datenschutzrechtlichen Einordnung

Der Vermieter bleibt Verantwortlicher; die Online-Einsicht ist eine weitere Verarbeitung in seinem Auftrag und nach
seiner Weisung (Freigabe je Mieter). NELA bleibt Auftragsverarbeiter. Die AVV wäre um den Zweck „Bereitstellung der
Abrechnung und der Belege zur Einsicht durch den Mieter“, das Abrufprotokoll und die Speicherdauer der Zugänge zu
ergänzen. Die Datenschutzhinweise für Mieter gibt der Vermieter; NELA stellt eine Textvorlage bereit.

## Fragen

1. **Rollen und AVV:** Bleibt NELA bei diesem Weg Auftragsverarbeiter, oder entsteht durch die Bereitstellung an
   Mieter eine eigene Verantwortlichkeit? Welche Änderungen der AVV sind nötig (Zweck, Datenkategorien, Protokoll,
   Speicherdauer, Unterauftragsverarbeiter unverändert)?
2. **Belegeinsicht nach § 259 BGB:** Genügt ein Link per E-Mail bzw. ein QR-Code mit Zugangscode im Brief, um Einsicht
   zu gewähren? Ersetzt die Online-Einsicht die Einsicht vor Ort oder Kopien, oder ergänzt sie diese nur? Ist der
   vorgeschlagene Satz im Anschreiben richtig?
3. **Daten Dritter auf Belegen:** Welche Belege dürfen ungeschwärzt online gezeigt werden? Genügt die Möglichkeit
   des Vermieters, einzelne Belege auszublenden, oder sollten bestimmte Belegarten (zum Beispiel Messdienstlisten
   aller Wohnungen) standardmäßig ausgeblendet sein?
4. **Datenschutzhinweise für Mieter:** Wer muss sie geben (der Vermieter als Verantwortlicher, mit NELAs Vorlage), und
   was müssen sie zur Online-Einsicht enthalten?
5. **Dauer des Zugangs:** Ist „drei Monate nach Ende der Einwendungsfrist“ angemessen, oder sollte der Zugang kürzer
   oder länger offen sein? Gibt es Gründe, das Abrufprotokoll länger als den Zugang aufzubewahren?
6. **Für später:** Wenn Mieter Einwendungen online erheben könnten – was müsste das Formular sagen, und was gilt als
   Nachweis des Zugangs beim Vermieter?

Bitte die Antworten je Frage kurz begründen; Änderungswünsche am Ablauf oder am Text bitte direkt hier vermerken.
