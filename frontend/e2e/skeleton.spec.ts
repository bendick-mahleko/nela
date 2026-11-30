import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page } from "@playwright/test";

/**
 * Build plan Stage 1: the walking skeleton in the browser. The start page and every wizard step
 * render in German, the step navigation works by keyboard-reachable links, and every page passes
 * axe (WCAG 2.1 A and AA, NF-09) on desktop and at 375 px (NF-10).
 */
const steps = ["objekt", "mieter", "kosten", "verteilung", "pruefen", "versand"];

async function expectAccessible(page: Page) {
  const results = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
  expect(results.violations, JSON.stringify(results.violations, null, 2)).toEqual([]);
}

test("start page leads into the wizard", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator("html")).toHaveAttribute("lang", "de");
  await expect(page.getByRole("heading", { level: 1 })).toContainText("Betriebskostenabrechnung");
  await expectAccessible(page);

  await page.getByRole("link", { name: "Abrechnung beginnen" }).click();
  await expect(page).toHaveURL(/\/abrechnung\/objekt$/);
});

test("every wizard step renders, is accessible and links to the next", async ({ page }) => {
  for (const [i, slug] of steps.entries()) {
    await page.goto(`/abrechnung/${slug}`);
    const nav = page.getByRole("navigation", { name: "Schritte der Abrechnung" });
    await expect(nav.getByRole("listitem")).toHaveCount(steps.length);
    await expect(nav.locator('[aria-current="step"]')).toHaveAttribute("href", `/abrechnung/${slug}`);
    await expect(page.getByText(`Schritt ${i + 1} von ${steps.length}`)).toBeVisible();
    await expectAccessible(page);
  }

  await page.goto("/abrechnung/objekt");
  await page.getByRole("link", { name: "Weiter" }).click();
  await expect(page).toHaveURL(/\/abrechnung\/mieter$/);
  await page.getByRole("link", { name: "Zurück" }).click();
  await expect(page).toHaveURL(/\/abrechnung\/objekt$/);
});

test("unknown steps are not found", async ({ page }) => {
  const response = await page.goto("/abrechnung/gibt-es-nicht");
  expect(response?.status()).toBe(404);
});

test("pages carry a content security policy that lets their own scripts run", async ({ page }) => {
  const errors: string[] = [];
  page.on("console", (message) => {
    if (message.type() === "error") errors.push(message.text());
  });
  const response = await page.goto("/abrechnung/objekt");
  expect(response?.headers()["content-security-policy"]).toContain("default-src 'self'");
  await page.waitForLoadState("networkidle");
  // A script blocked by the CSP (e.g. a missing nonce) shows up as a console error.
  expect(errors).toEqual([]);
});

test.describe("full stack", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");

  test("the health panel shows nela-api, database, bucket and worker UP", async ({ page }) => {
    await page.goto("/");
    await expect(page.getByTestId("health").getByRole("status")).toHaveAttribute("data-status", "UP");
  });
});
