import React from "react";
import { useSelector } from "react-redux";
import { Callout } from "@appsmith/ads";
import { getAppsmithConfigs } from "ee/configs";
import {
  createMessage,
  INVITE_USERS_NO_EMAIL_ASK_ADMIN,
  INVITE_USERS_NO_EMAIL_GENERATE_LINK,
  INVITE_USERS_NO_EMAIL_OPEN_ACCOUNT_RECOVERY,
} from "ee/constants/messages";
import { isAccountRecoveryAvailable } from "ee/pages/AdminSettings/AccountRecovery";
import { SettingCategories } from "ee/pages/AdminSettings/config/types";
import { adminSettingsCategoryUrl } from "ee/RouteBuilder";
import { selectFeatureFlags } from "ee/selectors/featureFlagsSelectors";
import { isMultiOrgFFEnabled } from "ee/utils/planHelpers";
import { getCurrentUser } from "selectors/usersSelectors";

export const INVITE_WITHOUT_EMAIL_NOTE_TEST_ID = "t--invite-without-email-note";

/**
 * A note for the invite form. Show it after an invite succeeds.
 *
 * On an instance with no email service, an invitation sends no email. The
 * invited person can sign in only with an activation link from Admin settings,
 * Account recovery.
 *
 * - The user may generate links: the note links to Account recovery.
 * - The user may not: the note says to ask an instance administrator.
 * - The instance has an email service, is Appsmith Cloud, or has several
 *   organizations: renders nothing.
 */
export default function InviteWithoutEmailNote() {
  const user = useSelector(getCurrentUser);
  const featureFlags = useSelector(selectFeatureFlags);
  const { cloudHosting, mailEnabled } = getAppsmithConfigs();

  // Appsmith Cloud and an instance with several organizations have no
  // Account recovery, so the note has no advice to give there.
  if (mailEnabled || cloudHosting || isMultiOrgFFEnabled(featureFlags)) {
    return null;
  }

  const canGenerateLinks = isAccountRecoveryAvailable(user, featureFlags);

  return (
    <div
      className="mt-4"
      data-testid={INVITE_WITHOUT_EMAIL_NOTE_TEST_ID}
      role="status"
    >
      {canGenerateLinks ? (
        <Callout
          kind="warning"
          links={[
            {
              children: createMessage(
                INVITE_USERS_NO_EMAIL_OPEN_ACCOUNT_RECOVERY,
              ),
              to: adminSettingsCategoryUrl({
                category: SettingCategories.ACCOUNT_RECOVERY,
              }),
            },
          ]}
        >
          {createMessage(INVITE_USERS_NO_EMAIL_GENERATE_LINK)}
        </Callout>
      ) : (
        <Callout kind="warning">
          {createMessage(INVITE_USERS_NO_EMAIL_ASK_ADMIN)}
        </Callout>
      )}
    </div>
  );
}
