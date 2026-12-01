import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 11 tools in the browser: the parallel-run comparison on the review step (a
 * difference stays open until it is explained) and the feedback page with the price and
 * trace-appendix questions. Beta codes and the open-comparison figure: BetaIT.
 */
test.describe("Stage 11: beta tools (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(120_000);

  async function api(page: Page, path: string, data: unknown) {
    const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
    const response = await page.request.post(`/api/v1${path}`, {
      headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf), "Idempotency-Key": crypto.randomUUID() },
      data,
    });
    expect(response.ok(), `${path}: ${response.status()} ${await response.text()}`).toBe(true);
    return response.json();
  }

  test("the landlord compares NELA with the original statement and explains a difference", async ({ page }) => {
    await signedIn(page, "beta-compare");
    const property = await api(page, "/properties", {
      street: "Lindenstraße 5",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "100.00",
    });
    const unit = await api(page, `/properties/${property.id}/units`, {
      name: "Erdgeschoss",
      livingArea: "100.00",
      occupants: 2,
    });
    await api(page, `/units/${unit.id}/tenancies`, {
      tenantNames: ["Anna Erdmann"],
      startDate: "2025-01-01",
      prepayments: [{ validFrom: "2025-01-01", operatingCosts: "100.00", heating: "0.00" }],
    });
    const period = await api(page, `/properties/${property.id}/periods`, {
      dateFrom: "2026-01-01",
      dateTo: "2026-12-31",
    });
    await api(page, `/periods/${period.id}/costs`, {
      category: "GRUNDSTEUER",
      description: "Grundsteuer",
      amount: "1000.00",
      passableAmount: "1000.00",
      labourAmount: "0.00",
      key: { type: "LIVING_AREA" },
    });

    await page.goto("/abrechnung/pruefen");
    const comparison = page.getByTestId("comparison");
    await expect(comparison).toContainText("Ein Mieter ist noch offen");
    const row = comparison.getByTestId("comparison-row");
    // NELA: 1,000 € costs, 1,200 € prepaid → refund of 200 €. The original said 1,050 € and -150 €.
    await row.getByLabel("Gesamtkosten laut Ihrer Abrechnung").fill("1.050,00");
    await row.getByLabel("Ergebnis laut Ihrer Abrechnung").fill("-150,00");
    await row.getByLabel("Ergebnis laut Ihrer Abrechnung").blur();
    await expect(row.getByTestId("comparison-status")).toHaveAttribute("data-status", "OPEN");
    await expect(row).toContainText("-50,00 €");
    await row
      .getByLabel("Woher kommt der Unterschied?")
      .fill("Im Original waren 50 € Kontoführung enthalten, die nicht umlagefähig sind.");
    await row.getByLabel("Woher kommt der Unterschied?").blur();
    await expect(row.getByTestId("comparison-status")).toHaveAttribute("data-status", "EXPLAINED");
    await expect(page.getByTestId("comparison-open")).toContainText("Alle Mieter sind abgeglichen");
    await expectAccessible(page);
  });

  test("feedback with the price and trace-appendix questions", async ({ page }) => {
    await signedIn(page, "beta-feedback");
    await page.getByRole("link", { name: "Feedback (Beta)" }).click();
    await expect(page.getByRole("heading", { name: "Ihre Rückmeldung zur Beta" })).toBeVisible();
    await expectAccessible(page);
    await page.getByLabel("Worum geht es?").selectOption("PRICE");
    await page.getByLabel("Ihre Nachricht").fill("Für zwei Häuser wäre mir das einen Jahresbeitrag wert.");
    await page.getByLabel(/Was wäre Ihnen NELA pro Jahr wert/).fill("49,00");
    await page.getByLabel("Nein, das verwirrt eher").check();
    await page.getByRole("button", { name: "Rückmeldung senden" }).click();
    await expect(page.getByRole("status")).toContainText("Vielen Dank");
  });
});
