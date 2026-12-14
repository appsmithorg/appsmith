import type { User } from "constants/userConstants";
import { getAppsmithConfigs } from "ee/configs";
import type { FeatureFlags } from "ee/entities/FeatureFlag";
import { config, shouldRegisterAccountRecovery } from "./accountRecovery";

jest.mock("ee/configs", () => ({
  ...jest.requireActual("ee/configs"),
  getAppsmithConfigs: jest.fn(),
}));

jest.mock("ce/pages/AdminSettings/AccountRecovery", () => ({
  ...jest.requireActual("ce/pages/AdminSettings/AccountRecovery/availability"),
  AccountRecoveryPage: () => null,
}));

const getConfigs = getAppsmithConfigs as jest.Mock;

const makeUser = (overrides: Partial<User>): User =>
  ({ isSuperUser: false, ...overrides }) as User;

const flags = (multiOrg: boolean) =>
  ({ license_multi_org_enabled: multiOrg }) as FeatureFlags;

describe("shouldRegisterAccountRecovery", () => {
  beforeEach(() => {
    getConfigs.mockReturnValue({ cloudHosting: false });
  });

  it("should_register_when_instanceAdministratorOnSelfHostedSingleOrg", () => {
    expect(
      shouldRegisterAccountRecovery(
        makeUser({ isSuperUser: true }),
        flags(false),
      ),
    ).toBe(true);
  });

  it("should_notRegister_when_multiOrg", () => {
    expect(
      shouldRegisterAccountRecovery(
        makeUser({ isSuperUser: true }),
        flags(true),
      ),
    ).toBe(false);
  });

  it("should_notRegister_when_appsmithCloud", () => {
    getConfigs.mockReturnValue({ cloudHosting: true });

    expect(
      shouldRegisterAccountRecovery(
        makeUser({ isSuperUser: true }),
        flags(false),
      ),
    ).toBe(false);
  });

  it("should_notRegister_when_notInstanceAdministrator", () => {
    expect(
      shouldRegisterAccountRecovery(
        makeUser({ isSuperUser: false, adminSettingsVisible: true }),
        flags(false),
      ),
    ).toBe(false);
    expect(shouldRegisterAccountRecovery(undefined, flags(false))).toBe(false);
  });

  it("should_useTheAccountRecoverySlugUnderUserManagement", () => {
    expect(config.type).toBe("account-recovery");
    expect(config.categoryType).toBe("user-management");
    expect(config.title).toBe("Account recovery");
  });
});
