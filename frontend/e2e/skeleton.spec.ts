import { expect, test } from "@playwright/test";
import { expectAccessible } from "./support";

/**
 * Build plan Stage 1: the walking skeleton in the browser. Public pages render in German, pass axe
 * (WCAG 2.1 A and AA, NF-09) on desktop and at 375 px (NF-10), and the wizard needs sign-in.
 */
test("start page leads into the wizard, which asks anonymous visitors to sign in", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator("html")).toHaveAttribute("lang", "de");
  await expect(page.getByRole("heading", { level: 1 })).toContainText("Betriebskostenabrechnung");
  await expectAccessible(page);

  await page.getByRole("link", { name: "Abrechnung beginnen" }).click();
  await expect(page).toHaveURL(/\/anmelden\?next=%2Fabrechnung%2Fobjekt$/);
});

test("sign-in, sign-up, password reset and legal pages are accessible", async ({ page }) => {
  for (const path of [
    "/anmelden",
    "/registrieren",
    "/anmelden/passwort-vergessen",
    "/nutzungsbedingungen",
    "/auftragsverarbeitung",
  ]) {
    await page.goto(path);
    await expect(page.getByRole("heading", { level: 1 })).toBeVisible();
    await expectAccessible(page);
  }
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
  const response = await page.goto("/anmelden");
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
