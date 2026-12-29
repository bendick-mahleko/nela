import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, PASSWORD, signedIn, simulateClient, tokenFromMail, uniqueEmail } from "./support";

/**
 * Build plan Stage 14 (Release 2) in the browser: units and tenants from the CSV template (PT-06), and
 * the tax advisor's read-only "Unterlagen" page. Import rules and the advisor's permissions are covered
 * by ReleaseTwoIT, OCR by OcrTest.
 */
test.describe("Stage 14: Release 2 (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(180_000);

  async function post(page: Page, path: string, data: unknown) {
    const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
    const response = await page.request.post(`/api/v1${path}`, {
      headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf), "Idempotency-Key": crypto.randomUUID() },
      data,
    });
    expect(response.ok(), `${path}: ${response.status()} ${await response.text()}`).toBe(true);
    return response.json();
  }

  const CSV = [
    "Wohnung;Etage;Wohnfläche (m²);Personen;Mieter (mehrere mit Komma);Einzug;Auszug;Vorauszahlung Betriebskosten (€/Monat);Vorauszahlung Heizung (€/Monat);E-Mail;Anschrift für die Abrechnung",
    "Erdgeschoss;EG;72,00;2;Anna Erdmann;01.01.2024;;75,00;95,00;;",
    "Obergeschoss;1. OG;58,00;1;Ben Ober;01.05.2023;;55,00;70,00;;",
  ].join("\r\n");

  test("units and tenants are imported from the CSV template", async ({ page }) => {
    await signedIn(page, "csvimport");
    await post(page, "/properties", {
      street: "Ahornweg 2",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "130.00",
    });
    await page.goto("/abrechnung/mieter");
    const importer = page.getByRole("region", { name: "Wohnungen und Mieter aus einer Tabelle übernehmen" });
    await expect(importer.getByRole("link", { name: "Vorlage herunterladen (CSV)" })).toBeVisible();
    await importer
      .locator('input[type="file"]')
      .setInputFiles({ name: "mieter.csv", mimeType: "text/csv", buffer: Buffer.from("\uFEFF" + CSV, "utf-8") });
    const preview = importer.getByTestId("import-preview");
    await expect(preview).toContainText("2 neue Wohnungen");
    await expect(preview).toContainText("Erdgeschoss: Anna Erdmann ab 01.01.2024");
    await expectAccessible(page);
    await importer.getByRole("button", { name: "Wohnungen und Mieter anlegen" }).click();
    await expect(page.getByRole("heading", { name: /Erdgeschoss/ })).toBeVisible();
    await expect(page.getByRole("heading", { name: /Obergeschoss/ })).toBeVisible();
  });

  test("an Excel CSV in Windows-1252 keeps its umlauts and multi-line addresses", async ({ page }) => {
    await signedIn(page, "csv1252");
    const property = await post(page, "/properties", {
      street: "Lindenweg 4",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "72.00",
    });
    // "CSV (Trennzeichen-getrennt)" from German Excel: Windows-1252, address with Alt+Enter in quotes.
    const rows = [
      CSV.split("\r\n")[0],
      'Erdgeschoss;EG;72,00;2;Jürgen Müller;01.01.2024;;75,00;95,00;;"Neue Straße 1\r\n04103 Leipzig"',
    ].join("\r\n");
    const cp1252 = Buffer.from([...rows].map((c) => (c === "€" ? 0x80 : c.charCodeAt(0))));
    await page.goto("/abrechnung/mieter");
    const importer = page.getByRole("region", { name: "Wohnungen und Mieter aus einer Tabelle übernehmen" });
    await importer
      .locator('input[type="file"]')
      .setInputFiles({ name: "mieter.csv", mimeType: "text/csv", buffer: cp1252 });
    const preview = importer.getByTestId("import-preview");
    await expect(preview).toContainText("Erdgeschoss: Jürgen Müller ab 01.01.2024");
    await importer.getByRole("button", { name: "Wohnungen und Mieter anlegen" }).click();
    await expect(page.getByRole("heading", { name: /Erdgeschoss/ })).toBeVisible();
    await expect(page.getByLabel("Mieter", { exact: true }).first()).toHaveValue("Jürgen Müller");
    await expect(page.getByLabel("Anschrift für Post").first()).toHaveValue("Neue Straße 1\n04103 Leipzig");
    // Stored as imported: umlauts intact, the address keeps its line break (one line each on the letter).
    const units = await (await page.request.get(`/api/v1/properties/${property.id}/units`)).json();
    const unit = units.find((u: { name: string }) => u.name === "Erdgeschoss");
    const tenancies = await (await page.request.get(`/api/v1/units/${unit.id}/tenancies`)).json();
    expect(tenancies[0].tenantNames).toEqual(["Jürgen Müller"]);
    expect(tenancies[0].correspondenceAddress).toBe("Neue Straße 1\n04103 Leipzig");
  });

  test("the tax advisor is invited and only reads the Unterlagen page, also at 375 px", async ({ page, browser }) => {
    await signedIn(page, "steuer-owner");
    const advisorEmail = uniqueEmail("berater");
    await invite(page, advisorEmail);

    const context = await browser.newContext({ viewport: { width: 375, height: 800 } });
    const advisor = await context.newPage();
    await simulateClient(advisor);
    await signUpInvited(advisor, advisorEmail, await tokenFromMail(advisor.request, advisorEmail, "lädt Sie"));

    await expect(advisor).toHaveURL(/\/unterlagen$/);
    await expect(advisor.getByRole("heading", { level: 1 })).toContainText("Unterlagen");
    await expect(advisor.getByRole("link", { name: "Abrechnung" })).toHaveCount(0);
    await advisor.goto("/abrechnung/kosten");
    await expect(advisor).toHaveURL(/\/unterlagen$/);
    const overflow = await advisor.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow).toBe(false);
    await expectAccessible(advisor);
    await context.close();
  });

  test("a tax advisor accepts a second landlord's invitation and switches between the accounts at 375 px", async ({
    page,
    browser,
  }) => {
    const advisorEmail = uniqueEmail("berater-zwei");
    await signedIn(page, "switch-eins");
    await invite(page, advisorEmail);

    const context = await browser.newContext({ viewport: { width: 375, height: 800 } });
    const advisor = await context.newPage();
    await simulateClient(advisor);
    const firstToken = await tokenFromMail(advisor.request, advisorEmail, "lädt Sie");
    await signUpInvited(advisor, advisorEmail, firstToken);
    await expect(advisor).toHaveURL(/\/unterlagen$/);

    // The second landlord invites the same address; the advisor accepts while signed in.
    const second = await (await browser.newContext()).newPage();
    await signedIn(second, "switch-zwei");
    await invite(second, advisorEmail);
    let secondToken = firstToken;
    for (let i = 0; i < 60 && secondToken === firstToken; i++) {
      await advisor.waitForTimeout(500);
      secondToken = await tokenFromMail(advisor.request, advisorEmail, "lädt Sie");
    }
    expect(secondToken).not.toBe(firstToken);
    await advisor.goto(`/einladung?token=${secondToken}`);
    await expect(advisor.getByText("Sie wurden als Steuerberater zu „Haus switch-zwei“ eingeladen.")).toBeVisible();
    await expectAccessible(advisor);
    await advisor.getByRole("button", { name: "Einladung annehmen" }).click();
    await expect(advisor).toHaveURL(/\/unterlagen$/);

    await advisor.goto("/konto");
    const accounts = advisor.getByTestId("accounts").getByRole("listitem");
    await expect(accounts).toHaveCount(2);
    await expect(accounts.filter({ hasText: "Haus switch-zwei" })).toContainText("Aktuelles Konto");
    const overflow = await advisor.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow).toBe(false);
    await expectAccessible(advisor);

    await advisor.getByRole("button", { name: "Zum Konto Haus switch-eins wechseln" }).click();
    await expect(advisor).toHaveURL(/\/unterlagen$/);
    await advisor.goto("/konto");
    await expect(accounts.filter({ hasText: "Haus switch-eins" })).toContainText("Aktuelles Konto");
    await expect(advisor.getByRole("button", { name: "Zum Konto Haus switch-zwei wechseln" })).toBeVisible();
    await second.context().close();
    await context.close();
  });
});

async function invite(owner: Page, email: string) {
  await owner.goto("/konto");
  await owner.getByLabel("E-Mail-Adresse der eingeladenen Person").fill(email);
  await owner.getByLabel("Rolle").selectOption("TAX_ADVISOR");
  await owner.getByRole("button", { name: "Einladen" }).click();
  await expect(owner.getByTestId("members")).toContainText("Steuerberater (nur lesen)");
}

/** Signs up with the invited address through the API, then signs in through the form. */
async function signUpInvited(advisor: Page, email: string, invitationToken: string) {
  const policy = await (await advisor.request.get("/api/v1/auth/signup-policy")).json();
  await advisor.request.get("/api/v1/auth/session");
  const xsrf = (await advisor.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
  const signup = await advisor.request.post("/api/v1/auth/signup", {
    headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf) },
    data: {
      email,
      password: PASSWORD,
      displayName: "Stefan Berater",
      termsAccepted: true,
      termsVersion: policy.termsVersion,
      invitationToken,
    },
  });
  expect(signup.status()).toBe(202);
  await advisor.goto("/anmelden");
  await advisor.getByLabel("E-Mail-Adresse").fill(email);
  await advisor.getByLabel("Passwort").fill(PASSWORD);
  await advisor.getByRole("button", { name: "Anmelden" }).click();
}
