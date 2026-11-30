import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 5 exit gate in the browser: a landlord starts a statement period, enters costs by
 * category with the explanation shown, gets the "not passable" hint for a repair, uploads a receipt
 * photo, sees the totals per category, and finds everything again after a reload (NF-03). The
 * e-invoice pre-fill and the virus scan are covered end to end by CostsAndReceiptsIT.
 */
test.describe("Stage 5: costs and receipts (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(180_000);

  async function propertyViaApi(page: Page) {
    const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
    const created = await page.request.post("/api/v1/properties", {
      headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf), "Idempotency-Key": crypto.randomUUID() },
      data: { street: "Lindenstraße 5", postalCode: "04109", city: "Leipzig", totalLivingArea: "210.00" },
    });
    expect(created.status()).toBe(201);
  }

  test("costs are entered by category, with hints, a receipt and totals", async ({ page }) => {
    await signedIn(page, "costs");
    await propertyViaApi(page);
    await page.goto("/abrechnung/kosten");

    await page.getByLabel("Von").fill("2026-01-01");
    await page.getByLabel("Bis").fill("2026-12-31");
    await page.getByRole("button", { name: "Zeitraum anlegen" }).click();
    await expect(page.getByTestId("period-info")).toContainText("31.12.2027");
    await expectAccessible(page);

    // A water bill: the explanation of the category is shown with the picker (CE-01).
    await page.getByRole("button", { name: "Kosten hinzufügen" }).click();
    const water = page.getByRole("group", { name: "Position 1" });
    await water.getByLabel("Kostenart").selectOption("WASSERVERSORGUNG");
    await expect(water.getByText("Wasserzähler")).toBeVisible();
    await water.getByLabel("Bezeichnung").fill("Wasser 2026");
    await water.getByLabel("Betrag in Euro (brutto)").fill("1.240,00");
    await expect(water.locator('[data-save-state="saved"]')).toBeVisible();

    // A receipt photo, straight from the phone camera input or the file picker (CE-02).
    const png = Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), Buffer.alloc(64, 1)]);
    await water.getByLabel("Beleg hochladen (PDF, E-Rechnung, Foto)").setInputFiles({
      name: "wasser.png",
      mimeType: "image/png",
      buffer: png,
    });
    await expect(water.locator('[data-upload-state="done"]')).toHaveText("Beleg gespeichert.", { timeout: 90_000 });
    await expect(water.getByRole("link", { name: "Beleg ansehen" })).toBeVisible();
    await expect(water.locator('[data-save-state="saved"]')).toBeVisible();

    // A repair can't be passed on: the hint says so (CE-06).
    await page.getByRole("button", { name: "Kosten hinzufügen" }).click();
    const repair = page.getByRole("group", { name: "Position 2" });
    await repair.getByLabel("Kostenart").selectOption("INSTANDHALTUNG");
    await repair.getByLabel("Bezeichnung").fill("Reparatur Dachrinne");
    await repair.getByLabel("Betrag in Euro (brutto)").fill("480");
    await expect(repair.getByTestId("cost-hints")).toContainText("Vermieter");

    // The caretaker's invoice: part not passable, labour share for § 35a (CE-03, CE-05).
    await page.getByRole("button", { name: "Kosten hinzufügen" }).click();
    const janitor = page.getByRole("group", { name: "Position 3" });
    await janitor.getByLabel("Kostenart").selectOption("HAUSWART");
    await janitor.getByLabel("Bezeichnung").fill("Hausmeister 2026");
    await janitor.getByLabel("Betrag in Euro (brutto)").fill("1000");
    await janitor.getByLabel(/Ein Teil des Betrags/).check();
    await janitor.getByLabel("Umlagefähiger Teil in Euro").fill("700");
    await janitor.getByLabel(/Lohnkosten/).check();
    await janitor.getByLabel("Lohnanteil in Euro").fill("600");
    await janitor.getByLabel("Art der Leistung").selectOption("HOUSEHOLD_SERVICES");
    await expect(janitor.locator('[data-save-state="saved"]')).toBeVisible();

    const totals = page.getByTestId("cost-totals");
    await expect(totals).toContainText("2.720,00 €");
    await expect(totals).toContainText("1.940,00 €");
    await expect(page.getByTestId("missing-receipts")).toContainText("2 Positionen");
    await expectAccessible(page);

    // NF-03: everything is still there after a reload.
    await page.reload();
    await expect(page.getByRole("group", { name: "Position 3" }).getByLabel("Bezeichnung")).toHaveValue("Wasser 2026");
    await expect(page.getByTestId("cost-totals")).toContainText("2.720,00 €");
  });

  test("the costs step works on a 375 px phone screen", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await signedIn(page, "costs-mobile");
    await propertyViaApi(page);
    await page.goto("/abrechnung/kosten");
    await page.getByRole("button", { name: "Zeitraum anlegen" }).click();
    await page.getByRole("button", { name: "Kosten hinzufügen" }).click();
    await expect(page.getByRole("group", { name: "Position 1" }).getByLabel("Foto aufnehmen")).toBeAttached();
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow).toBe(false);
    await expectAccessible(page);
  });
});
