/**
 * The annual licence with Stripe Checkout and Billing (AC-02): checkout, customer portal, the signed
 * Stripe webhook and {@code licence_until}. Calculating is free; finalising needs a licence. Adapted
 * from ERIKA's billing module (ADR 0002). Owns {@code billing_account}, {@code stripe_event}. Built in Stage 8.
 */
@ApplicationModule(displayName = "Billing", allowedDependencies = {"platform", "contract", "properties", "identity"})
package de.nela.billing;

import org.springframework.modulith.ApplicationModule;
