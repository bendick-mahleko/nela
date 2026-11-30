import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 7 in the browser: the landlord enters the sender, finalises the checked draft,
 * gets the PDFs, sends one tenant's statement by email and records the other's delivery by post,
 * and can start a correction. Frozen data, PDF/A, the landlord summary and the mail webhook are
 * covered by StatementsIT and StatementPdfTest.
 */
test.describe("Stage 7: finalise and send (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(180_000);

  async function api(page: Page, path: string, data: unknown) {
    const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
    const response = await page.request.post(`/api/v1${path}`, {
      headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf), "Idempotency-Key": crypto.randomUUID() },
      data,
    });
    expect(response.ok(), `${path}: ${response.status()} ${await response.text()}`).toBe(true);
    return response.json();
  }

  async function houseViaApi(page: Page) {
    const property = await api(page, "/properties", {
      street: "Lindenstraße 5",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "130.00",
    });
    for (const [name, area, tenant, email] of [
      ["Erdgeschoss", "72.00", "Anna Erdmann", `anna-${Date.now()}@example.org`],
      ["Obergeschoss", "58.00", "Ben Ober", undefined],
    ] as const) {
      const unit = await api(page, `/properties/${property.id}/units`, { name, livingArea: area, occupants: 2 });
      await api(page, `/units/${unit.id}/tenancies`, {
        tenantNames: [tenant],
        startDate: "2025-01-01",
        ...(email ? { email } : {}),
        prepayments: [{ validFrom: "2025-01-01", operatingCosts: "80.00", heating: "0.00" }],
      });
    }
    const period = await api(page, `/properties/${property.id}/periods`, {
      dateFrom: "2027-01-01",
      dateTo: "2027-12-31",
    });
    await api(page, `/periods/${period.id}/costs`, {
      category: "GRUNDSTEUER",
      description: "Grundsteuer 2027",
      amount: "1300.00",
      passableAmount: "1300.00",
      labourAmount: "0.00",
      key: { type: "LIVING_AREA" },
    });
  }

  test("the landlord finalises, downloads, sends and records delivery", async ({ page }) => {
    await signedIn(page, "dispatch");
    await houseViaApi(page);
    await page.goto("/abrechnung/versand");
    await expect(page.getByTestId("deadline")).toContainText("31.12.2028");

    // Finalising waits for the sender details.
    await expect(page.getByRole("button", { name: "Abrechnung abschließen" })).toBeDisabled();
    await page.getByLabel("Ihr Name").fill("Erika Vermieterin");
    await page.getByLabel("Straße und Hausnummer").fill("Lindenstraße 1");
    await page.getByLabel("Postleitzahl").fill("04109");
    await page.getByLabel("Ort", { exact: true }).fill("Leipzig");
    await page.getByLabel("IBAN (optional)").fill("DE89 3704 0044 0532 0130 00");
    await page.getByLabel("IBAN (optional)").blur();
    await expect(page.locator('#sender-save[data-save-state="saved"]')).toBeVisible();
    await expectAccessible(page);

    await page.getByLabel(/Ich habe den Entwurf geprüft/).check();
    await page.getByRole("button", { name: "Abrechnung abschließen" }).click();
    const version = page.getByTestId("version");
    await expect(version.getByRole("heading", { level: 2 })).toContainText("Fassung 1");
    await expect(version.getByTestId("documents")).toBeVisible({ timeout: 60_000 });
    await expect(version.getByRole("link", { name: /Abrechnung mit Anschreiben – Anna Erdmann/ })).toBeVisible();
    await expect(version.getByRole("link", { name: /Anlage V/ })).toBeVisible();

    // The PDF behind the link is a real PDF.
    const href = await version.getByRole("link", { name: /Anna Erdmann/ }).getAttribute("href");
    const pdf = await page.request.get(href!);
    expect(pdf.ok()).toBe(true);
    expect((await pdf.body()).subarray(0, 5).toString()).toBe("%PDF-");

    // Anna by email, Ben's delivery by post.
    const anna = page.getByTestId("tenant-delivery").filter({ hasText: "Anna Erdmann" });
    await anna.getByRole("button", { name: /Per E-Mail an/ }).click();
    await expect(anna.getByTestId("delivery-status")).toContainText(/Per E-Mail versandt am/, { timeout: 60_000 });
    const ben = page.getByTestId("tenant-delivery").filter({ hasText: "Ben Ober" });
    await expect(ben.getByRole("button", { name: /Per E-Mail/ })).toHaveCount(0);
    await ben.getByRole("button", { name: "Zustellung speichern" }).click();
    await expect(ben.getByTestId("delivery-status")).toContainText("Per Post verschickt am");
    await expectAccessible(page);

    // A correction reopens the period; version 1 stays listed.
    await page.getByRole("button", { name: "Korrektur beginnen" }).click();
    await page.getByRole("button", { name: "Ja, Abrechnung zur Korrektur öffnen" }).click();
    await expect(page.getByRole("heading", { name: "Korrigierte Abrechnung abschließen" })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Frühere Fassungen" })).toBeVisible();
  });

  test("the dispatch step works on a 375 px phone screen", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await signedIn(page, "dispatch-mobile");
    await houseViaApi(page);
    await page.goto("/abrechnung/versand");
    await expect(page.getByRole("heading", { name: "Absender und Bankverbindung" })).toBeVisible();
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow).toBe(false);
    await expectAccessible(page);
  });
});
