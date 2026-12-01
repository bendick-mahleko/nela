import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 13 (Release 1.1) in the browser: meters and readings feed the meter key (PT-05),
 * the HeizkostenV split is switched on (CA-05), and last year's property tax arrives as a draft that
 * the landlord confirms (CE-07). Amounts, the receipt pack and reproducibility are covered by
 * ReleaseOneOneIT and the reference cases rc35–rc45.
 */
test.describe("Stage 13: Release 1.1 (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(180_000);

  async function call(page: Page, method: "POST" | "GET", path: string, data?: unknown) {
    const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
    const response = await page.request.fetch(`/api/v1${path}`, {
      method,
      headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf), "Idempotency-Key": crypto.randomUUID() },
      data,
    });
    expect(response.ok(), `${path}: ${response.status()} ${await response.text()}`).toBe(true);
    return response.json();
  }

  async function house(page: Page, from: string, to: string) {
    const property = await call(page, "POST", "/properties", {
      street: "Ahornweg 2",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "130.00",
    });
    for (const [name, area, tenant] of [
      ["Erdgeschoss", "72.00", "Anna Erdmann"],
      ["Obergeschoss", "58.00", "Ben Ober"],
    ] as const) {
      const unit = await call(page, "POST", `/properties/${property.id}/units`, {
        name,
        livingArea: area,
        occupants: 2,
      });
      await call(page, "POST", `/units/${unit.id}/tenancies`, {
        tenantNames: [tenant],
        startDate: "2025-01-01",
        prepayments: [{ validFrom: "2025-01-01", operatingCosts: "80.00", heating: "60.00" }],
      });
    }
    const period = await call(page, "POST", `/properties/${property.id}/periods`, { dateFrom: from, dateTo: to });
    return { property, period };
  }

  async function cost(page: Page, periodId: string, category: string, description: string, amount: string) {
    return call(page, "POST", `/periods/${periodId}/costs`, {
      category,
      description,
      amount,
      passableAmount: amount,
      labourAmount: "0.00",
      key: { type: "LIVING_AREA" },
    });
  }

  test("meters and readings split the water by consumption; the HeizkostenV split is switched on", async ({ page }) => {
    await signedIn(page, "meters");
    const { period } = await house(page, "2028-01-01", "2028-12-31");
    const water = await cost(page, period.id, "WASSERVERSORGUNG", "Wasser 2028", "600.00");
    await page.goto("/abrechnung/verteilung");

    const meters = page.getByRole("region", { name: "Zähler und Zählerstände" });
    for (const unit of ["Erdgeschoss", "Obergeschoss"]) {
      await meters.getByLabel("Wo?").selectOption({ label: unit });
      await meters.getByLabel("Art").selectOption({ label: "Kaltwasser" });
      await meters.getByLabel("Bezeichnung").fill("Bad");
      await meters.getByRole("button", { name: "Zähler hinzufügen" }).click();
      await expect(meters.getByTestId("meter").filter({ hasText: unit })).toBeVisible();
    }
    for (const [unit, start, end] of [
      ["Erdgeschoss", "100", "140"],
      ["Obergeschoss", "50", "70"],
    ] as const) {
      const meter = meters.getByTestId("meter").filter({ hasText: unit });
      await meter.getByLabel("Stand am 31.12.2027 (Beginn)").fill(start);
      await meter.getByLabel("Stand am 31.12.2028 (Ende)").fill(end);
      await meter.getByLabel("Stand am 31.12.2028 (Ende)").blur();
      await expect(meter.locator('[data-save-state="saved"]')).toHaveCount(2);
    }

    const card = page.locator(`#key-${water.id}`);
    await card.getByLabel("Verteilerschlüssel").selectOption("METER");
    await card.getByLabel("Welche Zähler?").selectOption("COLD_WATER");
    await card.getByLabel("Welche Zähler?").blur();
    await expect(card.locator('[data-save-state="saved"]')).toBeVisible();

    const calc = await call(page, "GET", `/periods/${period.id}/calculation`);
    const share = (name: string) =>
      calc.statements.find((s: { tenantNames: string[] }) => s.tenantNames[0] === name).lines[0].share.amount;
    expect(share("Anna Erdmann")).toBe("400.00");
    expect(share("Ben Ober")).toBe("200.00");

    const split = page.getByRole("region", { name: "Heizkosten selbst verteilen (Heizkostenverordnung)" });
    await split.getByLabel(/Ich lese die Zähler selbst ab/).check();
    await split.getByLabel("Verbrauch der Heizung gemessen mit").selectOption("HEAT_COST_ALLOCATOR");
    await split.getByLabel("Verbrauch der Heizung gemessen mit").blur();
    await expect(page.locator('#split-save[data-save-state="saved"]')).toBeVisible();
    await expectAccessible(page);

    const saved = await call(page, "GET", `/periods/${period.id}`);
    expect(saved.heatingCostSplit.heatingMeterType).toBe("HEAT_COST_ALLOCATOR");
    expect(saved.heatingCostSplit.heatingByConsumptionPercent).toBe("70.00");
  });

  test("last year's property tax is offered as a draft and counts once confirmed", async ({ page }) => {
    await signedIn(page, "recurring");
    const { period } = await house(page, "2027-01-01", "2027-12-31");
    await cost(page, period.id, "GRUNDSTEUER", "Grundsteuer", "650.00");
    await cost(page, period.id, "GARTENPFLEGE", "Gartenpflege", "300.00");
    await call(page, "POST", `/periods/${period.id}/next`, {});

    await page.goto("/abrechnung/kosten");
    await expect(page.getByTestId("period-info")).toContainText("01.01.2028");
    await expect(page.getByTestId("drafts-open")).toContainText("Ein Vorschlag aus dem Vorjahr");
    const draft = page.getByTestId("cost-draft");
    await expect(draft).toHaveCount(1);
    await expectAccessible(page);
    await draft.getByRole("button", { name: "Prüfen und übernehmen" }).click();
    await expect(page.getByTestId("cost-draft")).toHaveCount(0);
    await expect(page.getByTestId("drafts-open")).toHaveCount(0);
  });

  test("the distribution step with meters works on a 375 px phone screen", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await signedIn(page, "meters-mobile");
    await house(page, "2028-01-01", "2028-12-31");
    await page.goto("/abrechnung/verteilung");
    await expect(page.getByRole("heading", { name: "Zähler und Zählerstände" })).toBeVisible();
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow).toBe(false);
    await expectAccessible(page);
  });
});
