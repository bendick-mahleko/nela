/**
 * Statement periods, rule-set selection, assembling {@code PeriodInput}, calling nela-calc, draft caching and warnings (CA-01 to CA-08). Built in Stages 5 and 6.
 */
@ApplicationModule(displayName = "Periods", allowedDependencies = {"platform", "contract", "properties", "tenancies", "costs"})
package de.nela.periods;

import org.springframework.modulith.ApplicationModule;
