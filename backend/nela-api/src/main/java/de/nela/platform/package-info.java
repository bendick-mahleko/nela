/**
 * Shared technical infrastructure: job queue, object storage, tenancy, web conventions,
 * security, health. Contains no business logic. Open so that every module can use it.
 *
 * <p>Adapted from ERIKA's {@code de.erika.platform} (ADR 0002); a shared platform-commons
 * library may replace it later.
 */
@ApplicationModule(displayName = "Platform", type = ApplicationModule.Type.OPEN)
package de.nela.platform;

import org.springframework.modulith.ApplicationModule;
