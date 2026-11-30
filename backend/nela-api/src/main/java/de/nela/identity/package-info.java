/**
 * Users, accounts, roles (OWNER, HELPER), sign-up with the accepted terms and AVV, sign-in with
 * optional TOTP, password reset, helper invitations (AC-03, NF-04, NF-05). Adapted from ERIKA's
 * identity module (ADR 0002). Owns {@code app_user}, {@code user_token}, {@code recovery_code},
 * {@code account}, {@code account_user}, {@code terms_acceptance}, {@code invitation}.
 */
@ApplicationModule(displayName = "Identity", allowedDependencies = {"platform", "contract"})
package de.nela.identity;

import org.springframework.modulith.ApplicationModule;
