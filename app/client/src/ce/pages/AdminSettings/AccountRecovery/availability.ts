import type { User } from "constants/userConstants";
import { getAppsmithConfigs } from "ee/configs";
import type { FeatureFlags } from "ee/entities/FeatureFlag";
import { isMultiOrgFFEnabled } from "ee/utils/planHelpers";

/**
 * True when the signed-in user may generate account recovery links here.
 * All three must hold, and the server enforces the same rules:
 *
 * - The user is an instance administrator.
 * - The instance is not Appsmith Cloud.
 * - The instance has one organization.
 */
export function isAccountRecoveryAvailable(
  user: User | undefined,
  featureFlags: FeatureFlags,
): boolean {
  const { cloudHosting } = getAppsmithConfigs();

  return (
    user?.isSuperUser === true &&
    !cloudHosting &&
    !isMultiOrgFFEnabled(featureFlags)
  );
}
