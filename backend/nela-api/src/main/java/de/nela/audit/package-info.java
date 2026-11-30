/**
 * Append-only, hash-chained audit log per account (Software Design §8). Listens to every
 * {@code platform.audit.AuditableEvent}; owns {@code audit_log}.
 */
@ApplicationModule(displayName = "Audit", allowedDependencies = {"platform"})
package de.nela.audit;

import org.springframework.modulith.ApplicationModule;
