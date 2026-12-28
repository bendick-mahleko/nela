import { expect, test } from "@playwright/test";
import { expectAccessible, PASSWORD, signedIn, simulateClient, tokenFromMail, uniqueEmail } from "./support";

/**
 * Build plan Stage 4 exit gate in the browser: a landlord signs up, confirms the address, sets up a
 * 3-unit property and two consecutive tenancies in one unit; an area difference shows a warning;
 * everything is saved automatically and still there after a reload (NF-03).
 */
test.describe("Stage 4: accounts, property and tenancy setup (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(120_000);

  test("sign-up through the form, with the terms and the data-processing agreement", async ({ page, request }) => {
    await simulateClient(page);
    const email = uniqueEmail("ui-signup");
    await page.goto("/registrieren");
    await page.getByLabel("Ihr Name").fill("Uta Ui");
    await page.getByLabel("E-Mail-Adresse").fill(email);
    await page.getByLabel("Passwort").fill(PASSWORD);
    await page.getByLabel("Name des Kontos").fill("Haus am Park");
    await page.getByRole("checkbox").check();
    await page.getByRole("button", { name: "Konto anlegen" }).click();
    await expect(page.getByRole("status")).toContainText("E-Mail geschickt");

    const token = await tokenFromMail(request, email, "bestätigen");
    await page.goto(`/anmelden/bestaetigen?token=${token}`);
    await expect(page.getByRole("status")).toContainText("bestätigt");
    await expectAccessible(page);
  });

  test("a 3-unit property and two tenancies in one unit are saved automatically", async ({ page }) => {
    await signedIn(page, "setup");
    await expect(page.getByTestId("account-name")).toHaveText("Haus setup");

    await page.getByLabel("Straße und Hausnummer").fill("Lindenstraße 5");
    await page.getByLabel("Postleitzahl").fill("04109");
    await page.getByLabel("Ort", { exact: true }).fill("Leipzig");
    await page.getByLabel("Gesamtwohnfläche (m²)").fill("210");
    await page.getByLabel("Energieträger").selectOption("ERDGAS");
    await expect(page.locator('[data-save-state="saved"]').first()).toBeVisible();

    const units = [
      ["Erdgeschoss", "72", "2"],
      ["1. Obergeschoss", "58", "1"],
      ["Dachgeschoss", "80", "3"],
    ];
    for (const [i, [name, area, persons]] of units.entries()) {
      await page.getByRole("button", { name: "Wohnung hinzufügen" }).click();
      const unit = page.getByRole("group", { name: `Wohnung ${i + 1}` });
      await unit.getByLabel("Bezeichnung").fill(name!);
      await unit.getByLabel("Wohnfläche (m²)").fill(area!);
      await unit.getByLabel("Personen").fill(persons!);
      await expect(unit.locator('[data-save-state="saved"]')).toBeVisible();
    }
    await expect(page.getByTestId("area-check")).toHaveAttribute("data-status", "OK");
    await expectAccessible(page);

    // PT-02: a unit area that doesn't fit the total shows a warning.
    await page.getByRole("group", { name: "Wohnung 1" }).getByLabel("Wohnfläche (m²)").fill("70,5");
    await expect(page.getByTestId("area-check")).toHaveAttribute("data-status", "MISMATCH");
    await expect(page.getByTestId("area-check")).toContainText("208,50 m²");

    // NF-03: after a reload everything is still there.
    await page.reload();
    await expect(page.getByLabel("Straße und Hausnummer")).toHaveValue("Lindenstraße 5");
    await expect(page.getByRole("group", { name: "Wohnung 3" }).getByLabel("Bezeichnung")).toHaveValue("Dachgeschoss");

    await page.getByRole("link", { name: "Weiter" }).click();
    await expect(page).toHaveURL(/\/abrechnung\/mieter$/);
    const middle = page.getByRole("region", { name: "1. Obergeschoss" });
    await middle.getByRole("button", { name: "Mietverhältnis hinzufügen" }).click();
    const first = middle.getByRole("group", { name: "Mietverhältnis 1" });
    await first.getByLabel("Mieter", { exact: true }).fill("Bernd Alt");
    await first.getByLabel("Mietbeginn").fill("2025-01-01");
    await first.getByLabel("Mietende").fill("2027-04-30");
    await first.getByRole("button", { name: "Änderung der Vorauszahlung hinzufügen" }).click();
    await first.getByLabel("Betriebskosten (€)").fill("150,00");
    await first.getByLabel("Heizkosten (€)").fill("90");
    await first.getByRole("checkbox", { name: "Gartenpflege" }).uncheck();
    await expect(first.locator('[data-save-state="saved"]')).toBeVisible();

    await middle.getByRole("button", { name: "Mietverhältnis hinzufügen" }).click();
    const second = middle.getByRole("group", { name: "Mietverhältnis 2" });
    await second.getByLabel("Mieter", { exact: true }).fill("Clara Neu, Tom Neu");
    await second.getByLabel("Mietbeginn").fill("2027-06-01");
    await expect(second.locator('[data-save-state="saved"]')).toBeVisible();
    await expect(middle.getByTestId("vacancies")).toContainText("Leerstand: 01.05.2027 bis 31.05.2027");
    await expectAccessible(page);

    // PT-03: an overlapping tenancy in the same unit is refused.
    await middle.getByRole("button", { name: "Mietverhältnis hinzufügen" }).click();
    const third = middle.getByRole("group", { name: "Mietverhältnis 3" });
    await third.getByLabel("Mieter", { exact: true }).fill("Dora Doppelt");
    await third.getByLabel("Mietbeginn").fill("2027-04-01");
    await expect(third.locator('[data-save-state="error"]')).toContainText("überschneidet");

    await page.reload();
    const reloaded = page.getByRole("region", { name: "1. Obergeschoss" });
    await expect(
      reloaded.getByRole("group", { name: "Mietverhältnis 1" }).getByLabel("Mieter", { exact: true }),
    ).toHaveValue("Bernd Alt");
    await expect(
      reloaded.getByRole("group", { name: "Mietverhältnis 1" }).getByRole("checkbox", { name: "Gartenpflege" }),
    ).not.toBeChecked();
    await expect(
      reloaded.getByRole("group", { name: "Mietverhältnis 2" }).getByLabel("Mieter", { exact: true }),
    ).toHaveValue("Clara Neu, Tom Neu");
    await expect(reloaded.getByRole("group", { name: "Mietverhältnis 3" })).toHaveCount(0);
  });

  test("the account page offers 2FA and helpers to the owner", async ({ page }) => {
    await signedIn(page, "konto");
    await page.getByRole("link", { name: "Konto" }).click();
    await expect(page.getByRole("heading", { name: "Zwei-Faktor-Anmeldung" })).toBeVisible();
    await page.getByLabel("Passwort zur Bestätigung").fill(PASSWORD);
    await page.getByRole("button", { name: "Zwei-Faktor-Anmeldung einrichten" }).click();
    await expect(page.getByTestId("totp-secret")).toBeVisible();
    await expect(page.getByRole("heading", { name: "Helfer" })).toBeVisible();
    await expectAccessible(page);
  });
});
