import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 6 in the browser: a cost without a key blocks finalising but not calculating and
 * links to the fix; the key is chosen in the distribution step; heating results come from the CSV
 * template and show as a separate block; CO2 figures are entered; the draft shows every tenant with
 * a formula behind each amount; hints can be marked as read. The numbers themselves are checked
 * against all reference cases by ReferenceCasesThroughApiIT.
 */
test.describe("Stage 6: distribution and draft review (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(180_000);

  async function api(
    page: Page,
    method: "POST" | "PATCH",
    path: string,
    data: unknown,
    headers: Record<string, string> = {},
  ) {
    const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
    const response = await page.request.fetch(`/api/v1${path}`, {
      method,
      headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf), "Idempotency-Key": crypto.randomUUID(), ...headers },
      data,
    });
    expect(response.ok(), `${method} ${path}: ${response.status()} ${await response.text()}`).toBe(true);
    return response.json();
  }

  /** A 2-unit gas-heated house with one tenant each, a 2027 period, property tax and a keyless garden bill. */
  async function houseViaApi(page: Page) {
    const property = await api(page, "POST", "/properties", {
      street: "Lindenstraße 5",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "130.00",
      energySource: "ERDGAS",
    });
    for (const [name, area, tenant] of [
      ["Erdgeschoss", "72.00", "Anna Erdmann"],
      ["Obergeschoss", "58.00", "Ben Ober"],
    ] as const) {
      const unit = await api(page, "POST", `/properties/${property.id}/units`, {
        name,
        livingArea: area,
        occupants: 2,
      });
      await api(page, "POST", `/units/${unit.id}/tenancies`, {
        tenantNames: [tenant],
        startDate: "2025-01-01",
        prepayments: [{ validFrom: "2025-01-01", operatingCosts: "60.00", heating: "90.00" }],
      });
    }
    const period = await api(page, "POST", `/properties/${property.id}/periods`, {
      dateFrom: "2027-01-01",
      dateTo: "2027-12-31",
    });
    const cost = (category: string, description: string, amount: string, key?: { type: string }) =>
      api(page, "POST", `/periods/${period.id}/costs`, {
        category,
        description,
        amount,
        passableAmount: amount,
        labourAmount: "0.00",
        ...(key ? { key } : {}),
      });
    await cost("GRUNDSTEUER", "Grundsteuer 2027", "1300.00", { type: "LIVING_AREA" });
    const garden = await cost("GARTENPFLEGE", "Gartenpflege 2027", "400.00");
    return { period, garden };
  }

  test("a keyless cost blocks finalising, gets its key, and the draft shows heating and traced numbers", async ({
    page,
  }) => {
    await signedIn(page, "review");
    const { garden } = await houseViaApi(page);

    // The draft is calculated anyway; the blocker links to the cost.
    await page.goto("/abrechnung/pruefen");
    await expect(page.getByTestId("readiness")).toContainText("Ein Punkt muss noch behoben werden");
    const blocker = page.locator('[data-severity="BLOCKER"]');
    await expect(blocker).toContainText("Gartenpflege 2027");
    await expect(blocker.getByRole("link", { name: "Jetzt beheben" })).toHaveAttribute(
      "href",
      `/abrechnung/kosten#cost-${garden.id}`,
    );
    await expect(page.getByTestId("landlord-summary")).toContainText("400,00 €");
    await expectAccessible(page);

    // Distribution step: choose the key, upload the heating template, enter the CO2 figures.
    await page.goto("/abrechnung/verteilung");
    const card = page.locator(`#key-${garden.id}`);
    await card.getByLabel("Verteilerschlüssel").selectOption("UNITS");
    await expect(card.locator('[data-save-state="saved"]')).toBeVisible();

    const csv = [
      "Messdienst;ista",
      "Einheit;Mieter (nur bei Ablesung zum Mieterwechsel);Heizkosten;Warmwasserkosten",
      "Erdgeschoss;;1.000,00;200,00",
      "Obergeschoss;;800,00;150,00",
      "Keller;;5,00;",
    ].join("\n");
    await page.getByLabel("Ausgefüllte Vorlage hochladen").setInputFiles({
      name: "ista.csv",
      mimeType: "text/csv",
      buffer: Buffer.from(csv, "utf-8"),
    });
    await expect(page.getByTestId("import-errors")).toContainText("Zeile 5");
    await expect(page.getByRole("textbox", { name: "Messdienst" })).toHaveValue("ista");
    await expect(page.getByTestId("heating-row").first().getByLabel("Heizkosten in Euro")).toHaveValue("1000,00");
    await expect(page.locator('#heating-save[data-save-state="saved"]')).toBeVisible();

    await page.getByLabel("CO2-Kosten laut Rechnung in Euro").fill("260,00");
    await page.getByLabel("CO2-Ausstoß in kg").fill("2210");
    await page.getByLabel("CO2-Ausstoß in kg").blur();
    await expect(page.locator('#co2-save[data-save-state="saved"]')).toBeVisible();
    await expectAccessible(page);

    // Review: ready, heating as its own block with the CO2 relief, a formula behind every share.
    await page.goto("/abrechnung/pruefen");
    await expect(page.getByTestId("readiness")).toContainText("kann abgeschlossen werden");
    const anna = page.getByTestId("statement").filter({ hasText: "Anna Erdmann" });
    await expect(anna.getByTestId("heating-block")).toContainText("ista");
    await expect(anna.getByTestId("heating-block")).toContainText("Entlastung CO2-Kosten");
    await anna.getByText("720,00 €").first().click();
    await expect(anna.locator("details p").first()).toContainText("1.300,00 €");
    await expect(page.getByTestId("cost-overview")).toContainText("Gartenpflege 2027");
    await expect(page.getByTestId("suggestion").first()).toContainText("Neue monatliche Vorauszahlung");
    await expectAccessible(page);

    // The surcharge slider changes the suggestion and is saved with the period (CA-08).
    const before = await page.getByTestId("suggestion").first().textContent();
    await page.getByLabel(/Zuschlag/).fill("10");
    await expect(page.locator('#surcharge-save[data-save-state="saved"]')).toBeVisible();
    await expect(page.getByTestId("suggestion").first()).not.toHaveText(before ?? "");
  });

  test("hints can be marked as read and shown again", async ({ page }) => {
    await signedIn(page, "hints");
    const { period } = await houseViaApi(page);
    // "Sonstige" costs must be named in the lease (hint, BR-03).
    await api(page, "POST", `/periods/${period.id}/costs`, {
      category: "SONSTIGE",
      description: "Dachrinnenreinigung",
      amount: "120.00",
      passableAmount: "120.00",
      labourAmount: "0.00",
      key: { type: "LIVING_AREA" },
    });
    await page.goto("/abrechnung/pruefen");
    const hint = page.locator('[data-severity="HINT"]').filter({ hasText: "Dachrinnenreinigung" });
    await hint.getByRole("button", { name: "Gelesen" }).click();
    await expect(hint.getByRole("button", { name: "Wieder anzeigen" })).toHaveAttribute("aria-pressed", "true");
    await page.reload();
    await expect(
      page
        .locator('[data-severity="HINT"]')
        .filter({ hasText: "Dachrinnenreinigung" })
        .getByRole("button", { name: "Wieder anzeigen" }),
    ).toBeVisible();
  });

  test("both steps work on a 375 px phone screen", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await signedIn(page, "review-mobile");
    await houseViaApi(page);
    for (const step of ["verteilung", "pruefen"]) {
      await page.goto(`/abrechnung/${step}`);
      await expect(page.getByRole("heading", { level: 2 }).first()).toBeVisible();
      const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
      expect(overflow, step).toBe(false);
      await expectAccessible(page);
    }
  });
});
