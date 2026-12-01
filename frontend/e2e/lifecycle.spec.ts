import { expect, test, type Page } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 8 in the browser: the deadline banner (AC-01), "Nächstes Jahr starten" with last
 * year's keys (AC-04), the data export and closing the account (AC-03). The licence lock (AC-02) is
 * covered by BillingIT; payments are off in the local stack, so everything is unlocked here.
 */
test.describe("Stage 8: deadlines, next year, export, closure (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");
  test.setTimeout(180_000);

  async function api(
    page: Page,
    method: "POST" | "PUT",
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
    expect(response.ok(), `${path}: ${response.status()} ${await response.text()}`).toBe(true);
    return response.json();
  }

  /** A finalised 2026 statement for a two-unit house, typed in through the API. */
  async function finalised2026(page: Page) {
    const property = await api(page, "POST", "/properties", {
      street: "Lindenstraße 5",
      postalCode: "04109",
      city: "Leipzig",
      totalLivingArea: "130.00",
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
        prepayments: [{ validFrom: "2025-01-01", operatingCosts: "80.00", heating: "0.00" }],
      });
    }
    const period = await api(page, "POST", `/properties/${property.id}/periods`, {
      dateFrom: "2026-01-01",
      dateTo: "2026-12-31",
    });
    for (const [category, key] of [
      ["GRUNDSTEUER", "LIVING_AREA"],
      ["GARTENPFLEGE", "UNITS"],
    ]) {
      await api(page, "POST", `/periods/${period.id}/costs`, {
        category,
        description: category,
        amount: "400.00",
        passableAmount: "400.00",
        labourAmount: "0.00",
        key: { type: key },
      });
    }
    await api(
      page,
      "PUT",
      "/statement-settings",
      {
        senderName: "Erika Vermieterin",
        street: "Lindenstraße 1",
        postalCode: "04109",
        city: "Leipzig",
        traceAppendix: false,
      },
      { "If-Match": '"0"' },
    );
    await api(page, "POST", `/periods/${period.id}/finalise`, {});
  }

  test("the deadline shows on every step, and the next year starts with last year's keys", async ({ page }) => {
    await signedIn(page, "nextyear");
    await finalised2026(page);

    await page.goto("/abrechnung/versand");
    await expect(page.getByTestId("deadline-banner")).toContainText("31.12.2027");
    await expect(page.getByTestId("documents")).toBeVisible({ timeout: 60_000 });
    await page.getByRole("button", { name: "Nächstes Jahr starten" }).click();

    await page.waitForURL("**/abrechnung/kosten");
    await expect(page.getByTestId("period-info")).toContainText("31.12.2027");
    await expect(page.getByTestId("deadline-banner")).toContainText("31.12.2028");
    // Last year's property tax waits as a draft (CE-07, Release 1.1); the new cost comes after it.
    await expect(page.getByTestId("cost-draft")).toHaveCount(1);
    await page.getByRole("button", { name: "Kosten hinzufügen" }).click();
    const cost = page.getByRole("group", { name: "Position 2" });
    await cost.getByLabel("Kostenart").selectOption("GARTENPFLEGE");
    await expect(cost.getByLabel("Verteilerschlüssel")).toHaveValue("UNITS");
    await expectAccessible(page);
  });

  test("the owner exports all data and can close the account and take it back", async ({ page }) => {
    await signedIn(page, "konto");
    await finalised2026(page);
    await page.goto("/konto");

    await page.getByRole("button", { name: "Export erstellen" }).click();
    const download = page.getByRole("link", { name: /herunterladen/ });
    await expect(download).toBeVisible({ timeout: 60_000 });
    const zip = await page.request.get((await download.getAttribute("href"))!);
    expect(zip.ok()).toBe(true);
    expect((await zip.body()).subarray(0, 2).toString()).toBe("PK");

    const name = (await page.getByRole("heading", { level: 1 }).textContent())!.replace("Konto: ", "").trim();
    await page.getByLabel(/Kontonamen eingeben/).fill("falsch");
    await page.getByRole("button", { name: "Konto kündigen" }).click();
    await expect(page.getByText("Der Name stimmt nicht")).toBeVisible();
    await page.getByLabel(/Kontonamen eingeben/).fill(name);
    await page.getByRole("button", { name: "Konto kündigen" }).click();
    await expect(page.getByTestId("closure-pending")).toContainText("werden alle Daten gelöscht");
    await expectAccessible(page);
    await page.getByRole("button", { name: "Kündigung zurücknehmen" }).click();
    await expect(page.getByRole("button", { name: "Konto kündigen" })).toBeVisible();
  });

  test("the account page works on a 375 px phone screen", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await signedIn(page, "konto-mobile");
    await page.goto("/konto");
    await expect(page.getByRole("heading", { name: "Ihre Daten exportieren" })).toBeVisible();
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow).toBe(false);
    await expectAccessible(page);
  });
});
