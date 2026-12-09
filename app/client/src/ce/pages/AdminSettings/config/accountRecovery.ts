import type { AdminConfigType } from "ee/pages/AdminSettings/config/types";
import {
  CategoryType,
  SettingCategories,
  SettingTypes,
} from "ee/pages/AdminSettings/config/types";
import { ACCOUNT_RECOVERY, createMessage } from "ee/constants/messages";
import {
  AccountRecoveryPage,
  isAccountRecoveryAvailable,
} from "../AccountRecovery";

export const config: AdminConfigType = {
  type: SettingCategories.ACCOUNT_RECOVERY,
  controlType: SettingTypes.PAGE,
  categoryType: CategoryType.USER_MANAGEMENT,
  title: createMessage(ACCOUNT_RECOVERY.title),
  icon: "key-2-line",
  component: AccountRecoveryPage,
  canSave: false,
} as AdminConfigType;

/**
 * Registers the page only for an instance administrator on a self-hosted
 * instance with one organization.
 */
export const shouldRegisterAccountRecovery = isAccountRecoveryAvailable;
