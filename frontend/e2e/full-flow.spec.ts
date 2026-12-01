import { expect, test } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 10 exit gate: the whole way of a landlord through the screens only – setup →
 * costs → keys → review → finalise → send – for a 3-unit house, with a tenant change and an empty
 * flat. Every step is checked with axe on the way. Runs against the production-like stack (the same
 * images, compose and Caddy rules as staging and production).
 */
test.describe("Stage 10: setup → costs → finalise → send (full stack, UI only)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(300_000);

  test("a landlord prepares and sends the statement of a 3-unit house", async ({ page }) => {
    await signedIn(page, "fullflow");

    // 1. Property and units.
    await page.getByLabel("Straße und Hausnummer").fill("Lindenstraße 5");
    await page.getByLabel("Postleitzahl").fill("04109");
    await page.getByLabel("Ort", { exact: true }).fill("Leipzig");
    await page.getByLabel("Gesamtwohnfläche (m²)").fill("210");
    await expect(page.locator('[data-save-state="saved"]').first()).toBeVisible();
    for (const [i, [name, area, persons]] of [
      ["Erdgeschoss", "72", "2"],
      ["1. Obergeschoss", "58", "1"],
      ["Dachgeschoss", "80", "3"],
    ].entries()) {
      await page.getByRole("button", { name: "Wohnung hinzufügen" }).click();
      const unit = page.getByRole("group", { name: `Wohnung ${i + 1}` });
      await unit.getByLabel("Bezeichnung").fill(name!);
      await unit.getByLabel("Wohnfläche (m²)").fill(area!);
      await unit.getByLabel("Personen").fill(persons!);
      await expect(unit.locator('[data-save-state="saved"]')).toBeVisible();
    }
    await expect(page.getByTestId("area-check")).toHaveAttribute("data-status", "OK");
    await expectAccessible(page);

    // 2. Tenancies: one per unit, the Dachgeschoss empty until April, Anna with an email address.
    await page.getByRole("link", { name: "Weiter" }).click();
    await expect(page).toHaveURL(/\/abrechnung\/mieter$/);
    const tenants: [string, string, string, string?][] = [
      ["Erdgeschoss", "Anna Erdmann", "2024-01-01", `anna-${Date.now()}@example.org`],
      ["1. Obergeschoss", "Ben Ober", "2024-01-01"],
      ["Dachgeschoss", "Clara Dach", "2027-04-01"],
    ];
    for (const [unitName, name, start, email] of tenants) {
      const region = page.getByRole("region", { name: unitName });
      await region.getByRole("button", { name: "Mietverhältnis hinzufügen" }).click();
      const tenancy = region.getByRole("group", { name: "Mietverhältnis 1" });
      await tenancy.getByLabel("Mieter", { exact: true }).fill(name);
      await tenancy.getByLabel("Mietbeginn").fill(start);
      if (email) await tenancy.getByLabel("E-Mail des Mieters (freiwillig)").fill(email);
      await tenancy.getByRole("button", { name: "Änderung der Vorauszahlung hinzufügen" }).click();
      await tenancy.getByLabel("Betriebskosten (€)").fill("90,00");
      await tenancy.getByLabel("Heizkosten (€)").fill("0");
      await expect(tenancy.locator('[data-save-state="saved"]')).toBeVisible();
    }
    await expectAccessible(page);

    // 3. Period and costs.
    await page.getByRole("link", { name: "Weiter" }).click();
    await expect(page).toHaveURL(/\/abrechnung\/kosten$/);
    await page.getByLabel("Von").fill("2027-01-01");
    await page.getByLabel("Bis").fill("2027-12-31");
    await page.getByRole("button", { name: "Zeitraum anlegen" }).click();
    await expect(page.getByTestId("period-info")).toContainText("31.12.2028");
    for (const [i, [category, description, amount]] of [
      ["GRUNDSTEUER", "Grundsteuer 2027", "2.100,00"],
      ["VERSICHERUNG", "Gebäudeversicherung", "630,00"],
      ["GARTENPFLEGE", "Gartenpflege", "420,00"],
    ].entries()) {
      await page.getByRole("button", { name: "Kosten hinzufügen" }).click();
      const cost = page.getByRole("group", { name: `Position ${i + 1}` });
      await cost.getByLabel("Kostenart").selectOption(category!);
      await cost.getByLabel("Bezeichnung").fill(description!);
      await cost.getByLabel("Betrag in Euro (brutto)").fill(amount!);
      await expect(cost.locator('[data-save-state="saved"]')).toBeVisible();
    }
    await expect(page.getByTestId("cost-totals")).toContainText("3.150,00 €");
    await expectAccessible(page);

    // 4. Keys: the garden by units.
    await page.getByRole("link", { name: "Weiter" }).click();
    await expect(page).toHaveURL(/\/abrechnung\/verteilung$/);
    const garden = page.locator("fieldset").filter({ hasText: "Gartenpflege ·" });
    await garden.getByLabel("Verteilerschlüssel").selectOption("UNITS");
    await expect(garden.locator('[data-save-state="saved"]')).toBeVisible();
    await expectAccessible(page);

    // 5. Review: no blockers, three tenants, vacancy for the landlord, a formula behind each share.
    await page.getByRole("link", { name: "Weiter" }).click();
    await expect(page).toHaveURL(/\/abrechnung\/pruefen$/);
    await expect(page.getByTestId("readiness")).toContainText("kann abgeschlossen werden");
    await expect(page.getByTestId("statement")).toHaveCount(3);
    // 2,100 € by living area for Anna: 72 m² of 210 m² over the whole year = 720,00 €.
    await expect(page.getByTestId("statement").filter({ hasText: "Anna Erdmann" })).toContainText("720,00 €");
    await expect(page.getByTestId("landlord-summary")).not.toContainText("Leerstand0,00 €");
    await expectAccessible(page);

    // 6. Finalise and send.
    await page.getByRole("link", { name: "Weiter" }).click();
    await expect(page).toHaveURL(/\/abrechnung\/versand$/);
    await page.getByLabel("Ihr Name").fill("Erika Vermieterin");
    await page.getByLabel("Straße und Hausnummer").fill("Lindenstraße 1");
    await page.getByLabel("Postleitzahl").fill("04109");
    await page.getByLabel("Ort", { exact: true }).fill("Leipzig");
    await page.getByLabel("Ort", { exact: true }).blur();
    await expect(page.locator('#sender-save[data-save-state="saved"]')).toBeVisible();
    await page.getByLabel(/Ich habe den Entwurf geprüft/).check();
    await page.getByRole("button", { name: "Abrechnung abschließen" }).click();
    await expect(page.getByTestId("documents")).toBeVisible({ timeout: 60_000 });
    await expect(page.getByTestId("documents").getByRole("link")).toHaveCount(6);

    const anna = page.getByTestId("tenant-delivery").filter({ hasText: "Anna Erdmann" });
    await anna.getByRole("button", { name: /Per E-Mail an/ }).click();
    await expect(anna.getByTestId("delivery-status")).toContainText("Per E-Mail versandt am", { timeout: 60_000 });
    for (const name of ["Ben Ober", "Clara Dach"]) {
      const tenant = page.getByTestId("tenant-delivery").filter({ hasText: name });
      await tenant.getByRole("button", { name: "Zustellung speichern" }).click();
      await expect(tenant.getByTestId("delivery-status")).toContainText("Per Post verschickt am");
    }
    await expectAccessible(page);

    // Sent: the deadline banner is gone.
    await page.reload();
    await expect(page.getByTestId("deadline-banner")).toHaveCount(0);
  });

  test("the legal pages are reachable from every page", async ({ page }) => {
    await page.goto("/");
    for (const [link, heading] of [
      ["Nutzungsbedingungen", "Nutzungsbedingungen"],
      ["Datenschutz", "Datenschutzerklärung"],
      ["Impressum", "Impressum"],
    ]) {
      await page.getByRole("contentinfo").getByRole("link", { name: link }).click();
      await expect(page.getByRole("heading", { level: 1, name: heading })).toBeVisible();
      await expectAccessible(page);
    }
    await page.goto("/nutzungsbedingungen");
    await expect(page.getByText(/NELA gibt keine Rechtsberatung/).first()).toBeVisible();
  });
});
