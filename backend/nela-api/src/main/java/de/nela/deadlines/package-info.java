/**
 * The 12-month deadline per period, the reminder schedule and notification emails (AC-01). Publishes {@code DeadlineApproaching}. Built in Stage 8.
 */
@ApplicationModule(displayName = "Deadlines", allowedDependencies = {"platform", "contract", "periods", "statements", "identity"})
package de.nela.deadlines;

import org.springframework.modulith.ApplicationModule;
