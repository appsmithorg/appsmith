import React from "react";
import {
  EMAIL_SETUP_DOC,
  GITHUB_SIGNUP_SETUP_DOC,
  GOOGLE_SIGNUP_SETUP_DOC,
} from "constants/ThirdPartyConstants";
import type { AdminConfigType } from "ee/pages/AdminSettings/config/types";
import {
  CategoryType,
  SettingCategories,
  SettingSubtype,
  SettingTypes,
} from "ee/pages/AdminSettings/config/types";
import type { AuthMethodType } from "pages/AdminSettings/Authentication/AuthPage";
import { AuthPage } from "pages/AdminSettings/Authentication/AuthPage";
import Google from "assets/images/Google.png";
import SamlSso from "assets/images/saml.svg";
import OIDC from "assets/images/oidc.svg";
import Github from "assets/images/Github.png";
import Lock from "assets/images/lock-password-line.svg";
import { useSelector } from "react-redux";
import {
  getThirdPartyAuths,
  getIsFormLoginEnabled,
} from "ee/selectors/organizationSelectors";
import {
  FORM_LOGIN_DESC,
  FORM_SIGNUP_TOGGLE_TEXT,
  GITHUB_AUTH_DESC,
  GOOGLE_AUTH_DESC,
  OIDC_AUTH_DESC,
  SAML_AUTH_DESC,
  SSO_SIGNUP_LABEL,
  SSO_SIGNUP_TOGGLE_TEXT,
  createMessage,
} from "ee/constants/messages";
import { isSAMLEnabled, isOIDCEnabled } from "ee/utils/planHelpers";
import { selectFeatureFlags } from "ee/selectors/featureFlagsSelectors";
import store from "store";
import { isMultiOrgFFEnabled } from "ee/utils/planHelpers";
import { getAppsmithConfigs } from "ee/configs";
import type { Setting } from "./types";

const featureFlags = selectFeatureFlags(store.getState());
const isMultiOrgEnabled = isMultiOrgFFEnabled(featureFlags);
const { mailEnabled } = getAppsmithConfigs();

/**
 * Refuses new accounts made on a first single sign-on sign-in. An unset value follows form signup, so the server
 * sends the value in effect. The toggle reads "allowed" when the setting is off, as the form signup toggle does.
 */
export const ssoSignupSetting: Setting = {
  id: "isSsoSignupDisabled",
  category: SettingCategories.FORM_AUTH,
  controlType: SettingTypes.TOGGLE,
  label: createMessage(SSO_SIGNUP_LABEL),
  toggleText: () => createMessage(SSO_SIGNUP_TOGGLE_TEXT),
};

export const FormAuth: AdminConfigType = {
  type: SettingCategories.FORM_AUTH,
  categoryType: CategoryType.USER_MANAGEMENT,
  controlType: SettingTypes.GROUP,
  title: "Form login",
  subText: createMessage(FORM_LOGIN_DESC),
  canSave: true,
  settings: [
    {
      id: "isFormLoginEnabled",
      category: SettingCategories.FORM_AUTH,
      controlType: SettingTypes.TOGGLE,
      label: "form login",
    },
    {
      id: "isSignupDisabled",
      category: SettingCategories.FORM_AUTH,
      controlType: SettingTypes.TOGGLE,
      label: "Form signup",
      toggleText: () => createMessage(FORM_SIGNUP_TOGGLE_TEXT),
    },
    ssoSignupSetting,
    {
      id: "emailVerificationEnabled",
      category: SettingCategories.FORM_AUTH,
      controlType: SettingTypes.TOGGLE,
      label: "email verification",
      isVisible: () => {
        return !isMultiOrgEnabled;
      },
      isDisabled: (settings) => {
        // Disabled when mail is not enabled, unless setting already enabled then enabled
        if (!settings) {
          return true;
        }

        if (settings.emailVerificationEnabled) {
          return false;
        }

        return !mailEnabled;
      },
    },
    {
      id: "APPSMITH_FORM_DISABLED_BANNER",
      category: SettingCategories.FORM_AUTH,
      controlType: SettingTypes.CALLOUT,
      label:
        "To enable email verification for form login, you must enable SMTP server from email settings",
      url: EMAIL_SETUP_DOC,
      calloutType: "warning",
      isVisible: (settings) => {
        // Visible when mail is disabled, unless setting already enabled then visible
        if (!settings) {
          return false;
        }

        if (settings.emailVerificationEnabled) {
          return false;
        }

        return !mailEnabled && !isMultiOrgEnabled;
      },
    },
    {
      id: "APPSMITH_FORM_CALLOUT_BANNER",
      category: SettingCategories.FORM_AUTH,
      controlType: SettingTypes.CALLOUT,
      label:
        "Please ensure that your SMTP settings are correctly configured to ensure that the verification emails can be delivered",
      calloutType: "warning",
      isVisible: (settings) => {
        // Visible when mail is enabled and setting is true
        if (!settings) {
          return false;
        }

        return (
          settings.emailVerificationEnabled && mailEnabled && !isMultiOrgEnabled
        );
      },
    },
    {
      id: "APPSMITH_FORM_ERROR_BANNER",
      category: SettingCategories.FORM_AUTH,
      controlType: SettingTypes.CALLOUT,
      label:
        "Valid SMTP settings not found. Signup with email verification will not work without SMTP configuration",
      calloutType: "error",
      isVisible: (settings) => {
        // Visible when mail is disabled but settings is true
        if (!settings) {
          return false;
        }

        if (
          !mailEnabled &&
          settings.emailVerificationEnabled &&
          !isMultiOrgEnabled
        ) {
          return true;
        }

        return false;
      },
    },
  ],
};

export const SingleOrgGoogleAuthSettings: Setting[] = [
  {
    id: "APPSMITH_OAUTH2_GOOGLE_READ_MORE",
    category: SettingCategories.GOOGLE_AUTH,
    controlType: SettingTypes.CALLOUT,
    label: "How to configure?",
    url: GOOGLE_SIGNUP_SETUP_DOC,
  },
  {
    id: "APPSMITH_OAUTH2_GOOGLE_JS_ORIGIN_URL",
    category: SettingCategories.GOOGLE_AUTH,
    controlType: SettingTypes.UNEDITABLEFIELD,
    label: "JavaScript origin URL",
    fieldName: "js-origin-url-form",
    value: "",
    tooltip:
      "This URL will be used while configuring the Google OAuth Client ID's authorized JavaScript origins",
    helpText: "Paste this URL in your Google developer console.",
  },
  {
    id: "APPSMITH_OAUTH2_GOOGLE_REDIRECT_URL",
    category: SettingCategories.GOOGLE_AUTH,
    controlType: SettingTypes.UNEDITABLEFIELD,
    label: "Redirect URL",
    fieldName: "redirect-url-form",
    value: "/login/oauth2/code/google",
    tooltip:
      "This URL will be used while configuring the Google OAuth Client ID's authorized redirect URIs",
    helpText: "Paste this URL in your Google developer console.",
  },
  {
    id: "APPSMITH_OAUTH2_GOOGLE_CLIENT_ID",
    category: SettingCategories.GOOGLE_AUTH,
    controlType: SettingTypes.TEXTINPUT,
    controlSubType: SettingSubtype.TEXT,
    label: "Client ID",
    isRequired: true,
  },
  {
    id: "APPSMITH_OAUTH2_GOOGLE_CLIENT_SECRET",
    category: SettingCategories.GOOGLE_AUTH,
    controlType: SettingTypes.TEXTINPUT,
    controlSubType: SettingSubtype.TEXT,
    label: "Client secret",
    isRequired: true,
  },
  {
    id: "APPSMITH_SIGNUP_ALLOWED_DOMAINS",
    category: SettingCategories.GOOGLE_AUTH,
    controlType: SettingTypes.TEXTINPUT,
    controlSubType: SettingSubtype.TEXT,
    label: "Allowed domains",
    placeholder: "domain1.com, domain2.com",
  },
];

export const GoogleAuth: AdminConfigType = {
  type: SettingCategories.GOOGLE_AUTH,
  categoryType: CategoryType.USER_MANAGEMENT,
  controlType: SettingTypes.GROUP,
  title: "Google authentication",
  subText: createMessage(GOOGLE_AUTH_DESC),
  canSave: true,
  settings: SingleOrgGoogleAuthSettings,
};

export const GithubAuth: AdminConfigType = {
  type: SettingCategories.GITHUB_AUTH,
  categoryType: CategoryType.USER_MANAGEMENT,
  controlType: SettingTypes.GROUP,
  title: "GitHub authentication",
  subText: createMessage(GITHUB_AUTH_DESC),
  canSave: true,
  settings: [
    {
      id: "APPSMITH_OAUTH2_GITHUB_READ_MORE",
      category: SettingCategories.GITHUB_AUTH,
      controlType: SettingTypes.CALLOUT,
      label: "How to configure?",
      url: GITHUB_SIGNUP_SETUP_DOC,
    },
    {
      id: "APPSMITH_OAUTH2_GITHUB_HOMEPAGE_URL",
      category: SettingCategories.GITHUB_AUTH,
      controlType: SettingTypes.UNEDITABLEFIELD,
      label: "Homepage URL",
      fieldName: "homepage-url-form",
      value: "",
      tooltip:
        "This URL will be used while configuring the GitHub OAuth Client ID's homepage URL",
      helpText: "Paste this URL in your GitHub developer settings.",
    },
    {
      id: "APPSMITH_OAUTH2_GITHUB_REDIRECT_URL",
      category: SettingCategories.GITHUB_AUTH,
      controlType: SettingTypes.UNEDITABLEFIELD,
      label: "Redirect URL",
      fieldName: "callback-url-form",
      value: "/login/oauth2/code/github",
      tooltip:
        "This URL will be used while configuring the GitHub OAuth Client ID's Authorization callback URL",
      helpText: "Paste this URL in your GitHub developer settings.",
    },
    {
      id: "APPSMITH_OAUTH2_GITHUB_CLIENT_ID",
      category: SettingCategories.GITHUB_AUTH,
      controlType: SettingTypes.TEXTINPUT,
      controlSubType: SettingSubtype.TEXT,
      label: "Client ID",
      isRequired: true,
    },
    {
      id: "APPSMITH_OAUTH2_GITHUB_CLIENT_SECRET",
      category: SettingCategories.GITHUB_AUTH,
      controlType: SettingTypes.TEXTINPUT,
      controlSubType: SettingSubtype.TEXT,
      label: "Client secret",
      isRequired: true,
    },
  ],
};

export const FormAuthCallout: AuthMethodType = {
  id: "APPSMITH_FORM_LOGIN_AUTH",
  category: SettingCategories.FORM_AUTH,
  label: "Form login",
  subText: createMessage(FORM_LOGIN_DESC),
  image: Lock,
  icon: "lock-password-line",
  isFeatureEnabled: true,
};

export const GoogleAuthCallout: AuthMethodType = {
  id: "APPSMITH_GOOGLE_AUTH",
  category: SettingCategories.GOOGLE_AUTH,
  label: "Google",
  subText: createMessage(GOOGLE_AUTH_DESC),
  image: Google,
  isFeatureEnabled: true,
};

export const GithubAuthCallout: AuthMethodType = {
  id: "APPSMITH_GITHUB_AUTH",
  category: SettingCategories.GITHUB_AUTH,
  label: "GitHub",
  subText: createMessage(GITHUB_AUTH_DESC),
  image: Github,
  isFeatureEnabled: true,
};

export const SamlAuthCallout: AuthMethodType = {
  id: "APPSMITH_SAML_AUTH",
  category: SettingCategories.SAML_AUTH,
  label: "SAML 2.0",
  subText: createMessage(SAML_AUTH_DESC),
  image: SamlSso,
  isFeatureEnabled: isSAMLEnabled(featureFlags),
};

export const OidcAuthCallout: AuthMethodType = {
  id: "APPSMITH_OIDC_AUTH",
  category: SettingCategories.OIDC_AUTH,
  label: "OIDC",
  subText: createMessage(OIDC_AUTH_DESC),
  image: OIDC,
  isFeatureEnabled: isOIDCEnabled(featureFlags),
};

const AuthMethods = [
  OidcAuthCallout,
  SamlAuthCallout,
  GoogleAuthCallout,
  GithubAuthCallout,
  FormAuthCallout,
];

function AuthMain() {
  FormAuthCallout.isConnected = useSelector(getIsFormLoginEnabled);
  const socialLoginList = useSelector(getThirdPartyAuths);

  GoogleAuth.isConnected = GoogleAuthCallout.isConnected =
    socialLoginList.includes("google");
  GithubAuth.isConnected = GithubAuthCallout.isConnected =
    socialLoginList.includes("github");

  return <AuthPage authMethods={AuthMethods} />;
}

export const config: AdminConfigType = {
  icon: "shield-user-line",
  type: SettingCategories.AUTHENTICATION,
  categoryType: CategoryType.USER_MANAGEMENT,
  controlType: SettingTypes.PAGE,
  title: "Authentication",
  canSave: false,
  children: [FormAuth, GoogleAuth, GithubAuth],
  component: AuthMain,
};
