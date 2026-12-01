/**
 * Tools for the beta (Stage 11, ADR 0014): the parallel-run comparison with the landlords' original
 * statements and in-app feedback with the price and trace-appendix questions. Off outside the beta.
 * Owns {@code beta_comparison}, {@code beta_feedback}.
 */
@ApplicationModule(displayName = "Beta", allowedDependencies = {"platform", "contract", "periods"})
package de.nela.beta;

import org.springframework.modulith.ApplicationModule;
