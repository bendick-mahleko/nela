/**
 * Finalising, snapshots, versioning, PDF jobs, sending, delivery log, landlord summary, prepayment letters (OD-01 to OD-06). Publishes {@code StatementFinalised}. Built in Stage 7.
 */
@ApplicationModule(displayName = "Statements", allowedDependencies = {"platform", "contract", "periods", "billing", "costs"})
package de.nela.statements;

import org.springframework.modulith.ApplicationModule;
