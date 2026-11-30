/**
 * Tenancies, tenants, prepayment history and the cost items agreed in the lease (PT-03, PT-04). Publishes {@code TenancyChanged}. Built in Stage 4.
 */
@ApplicationModule(displayName = "Tenancies", allowedDependencies = {"platform", "contract", "properties"})
package de.nela.tenancies;

import org.springframework.modulith.ApplicationModule;
