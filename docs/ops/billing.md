# Payments with Stripe (Stage 8, ADR 0011)

Calculating is free; finalising needs the annual licence. With `NELA_BILLING_ENABLED=false` (default) everything is
unlocked.

## One-time set-up in Stripe (test mode first)

1. **Products and prices.** One product "NELA Jahreslizenz" with two yearly recurring prices in EUR, VAT included:
   a flat price (59 €) and a per-unit price (19 €, quantity = units). Note the `price_…` ids.
2. **Payment methods.** Activate cards and SEPA direct debit; PayPal optionally (then `NELA_STRIPE_PAYPAL=true`).
3. **Customer portal.** Allow invoices, payment method updates and cancellation at period end.
4. **Webhook endpoint** `https://<domain>/api/v1/webhooks/stripe` with API version `2025-09-30.clover` and the
   events `customer.subscription.created`, `customer.subscription.updated`, `customer.subscription.deleted`. Note the
   signing secret `whsec_…`.

## Environment (`/opt/nela/.env`)

```
NELA_BILLING_ENABLED=true
NELA_PRICE_MODEL=FLAT            # or PER_UNIT
NELA_STRIPE_PRICE_FLAT=price_…
NELA_STRIPE_PRICE_PER_UNIT=price_…
NELA_STRIPE_SECRET_KEY=sk_test_…
NELA_STRIPE_WEBHOOK_SECRET=whsec_…
```

## Exit-gate check on staging

Buy the licence with Stripe's test card `4242 4242 4242 4242` (or the SEPA test IBAN `DE89 3704 0044 0532 0130 00`),
then finalise a period: before the payment the API answers `LICENCE_REQUIRED`, afterwards the PDFs are rendered.
