import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 12 in the browser: after delivery the landlord records a tenant's objection
 * (BR-02, counted for the season's dispute rate) and asks support a question. The late flag, the
 * owner-only rule, the support mail and the reproducibility check are covered by SeasonIT.
 */
test.describe("Stage 12: objections and support (full stack)", () => {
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
      street: "Birkenweg 3",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "60.00",
    });
    const unit = await api(page, `/properties/${property.id}/units`, {
      name: "Erdgeschoss",
      livingArea: "60.00",
      occupants: 1,
    });
    await api(page, `/units/${unit.id}/tenancies`, {
      tenantNames: ["Clara Weiß"],
      startDate: "2025-01-01",
      prepayments: [{ validFrom: "2025-01-01", operatingCosts: "50.00", heating: "0.00" }],
    });
    const period = await api(page, `/properties/${property.id}/periods`, {
      dateFrom: "2027-01-01",
      dateTo: "2027-12-31",
    });
    await api(page, `/periods/${period.id}/costs`, {
      category: "GRUNDSTEUER",
      description: "Grundsteuer 2027",
      amount: "480.00",
      passableAmount: "480.00",
      labourAmount: "0.00",
      key: { type: "LIVING_AREA" },
    });
  }

  test("the landlord records a tenant's objection after delivery", async ({ page }) => {
    await signedIn(page, "objection");
    await houseViaApi(page);
    await page.goto("/abrechnung/versand");
    await page.getByLabel("Ihr Name").fill("Erika Vermieterin");
    await page.getByLabel("Straße und Hausnummer").fill("Lindenstraße 1");
    await page.getByLabel("Postleitzahl").fill("04109");
    await page.getByLabel("Ort", { exact: true }).fill("Leipzig");
    await page.getByLabel("Ort", { exact: true }).blur();
    await expect(page.locator('#sender-save[data-save-state="saved"]')).toBeVisible();
    await page.getByLabel(/Ich habe den Entwurf geprüft/).check();
    await page.getByRole("button", { name: "Abrechnung abschließen" }).click();
    await expect(page.getByTestId("documents")).toBeVisible({ timeout: 60_000 });

    // No objection before the statement reached the tenant.
    const clara = page.getByTestId("tenant-delivery").filter({ hasText: "Clara Weiß" });
    await expect(clara.getByRole("button", { name: "Einwendung erfassen" })).toHaveCount(0);
    await clara.getByLabel("Oder: Zustellung eintragen").selectOption("HAND");
    await clara.getByRole("button", { name: "Zustellung speichern" }).click();
    await expect(clara.getByTestId("delivery-status")).toContainText(/am \d{2}\.\d{2}\.\d{4}/);

    await expect(clara).toContainText(/Einwendungen sind bis zum \d{2}\.\d{2}\.\d{4} möglich/);
    await clara.getByRole("button", { name: "Einwendung erfassen" }).click();
    const objection = clara.getByTestId("objection");
    const today = new Date().toLocaleDateString("sv-SE", { timeZone: "Europe/Berlin" });
    await objection.getByLabel("Eingegangen am").fill(today);
    await objection.getByLabel("Stand").selectOption("REJECTED");
    await objection.getByLabel(/Worum geht es/).fill("Grundsteuer zu hoch");
    await objection.getByLabel(/Worum geht es/).blur();
    await expect(objection.locator('[data-save-state="saved"]')).toBeVisible();
    await expectAccessible(page);

    await page.reload();
    const again = page.getByTestId("tenant-delivery").filter({ hasText: "Clara Weiß" }).getByTestId("objection");
    await expect(again.getByLabel("Stand")).toHaveValue("REJECTED");
    await expect(again.getByLabel(/Worum geht es/)).toHaveValue("Grundsteuer zu hoch");
    await expect(again.getByTestId("objection-late")).toHaveCount(0);
  });

  test("a question reaches support from the help page, also on a 375 px phone screen", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await signedIn(page, "support");
    await page.goto("/");
    await page.getByRole("contentinfo").getByRole("link", { name: "Hilfe" }).click();
    await expect(page.getByRole("heading", { level: 1, name: "Hilfe und Kontakt" })).toBeVisible();
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow).toBe(false);
    await expectAccessible(page);

    await page.getByRole("button", { name: "Nachricht senden" }).click();
    await expect(page.getByText("Bitte beschreiben Sie Ihr Anliegen.")).toBeVisible();
    await page.getByLabel("Worum geht es?").selectOption("STATEMENT");
    await page.getByLabel("Ihre Nachricht").fill("Wie gehe ich mit einer Einwendung um?");
    await page.getByRole("button", { name: "Nachricht senden" }).click();
    await expect(page.getByRole("status").filter({ hasText: "ist bei uns angekommen" })).toBeVisible();
  });
});
