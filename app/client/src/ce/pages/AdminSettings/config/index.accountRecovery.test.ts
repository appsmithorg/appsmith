/**
 * Loads the real `ce/pages/AdminSettings/config` module, which registers the
 * admin settings categories when it loads, and reads the registered slugs.
 */
interface InstanceState {
  isSuperUser: boolean;
  multiOrg: boolean;
  cloudHosting: boolean;
}

const ACCOUNT_RECOVERY_SLUG = "account-recovery";

function registeredSlugs(state: InstanceState): string[] {
  let slugs: string[] = [];

  jest.isolateModules(() => {
    jest.doMock("ee/configs", () => {
      const actual = jest.requireActual("ee/configs");

      return {
        ...actual,
        getAppsmithConfigs: () => ({
          ...actual.getAppsmithConfigs(),
          cloudHosting: state.cloudHosting,
        }),
      };
    });
    jest.doMock("selectors/usersSelectors", () => ({
      ...jest.requireActual("selectors/usersSelectors"),
      getCurrentUser: () => ({
        email: "person@example.com",
        isSuperUser: state.isSuperUser,
        // A user who may open admin settings without being a superuser.
        adminSettingsVisible: true,
      }),
    }));
    jest.doMock("ee/selectors/featureFlagsSelectors", () => ({
      ...jest.requireActual("ee/selectors/featureFlagsSelectors"),
      selectFeatureFlags: () => ({
        license_multi_org_enabled: state.multiOrg,
      }),
    }));

    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const ConfigFactory = require("ce/pages/AdminSettings/config").default;

    slugs = ConfigFactory.categories.map(
      (category: { slug: string }) => category.slug,
    );
  });

  return slugs;
}

const SELF_HOSTED_ADMIN: InstanceState = {
  isSuperUser: true,
  multiOrg: false,
  cloudHosting: false,
};

describe("Account recovery category registration", () => {
  afterEach(() => {
    jest.resetModules();
    jest.dontMock("ee/configs");
    jest.dontMock("selectors/usersSelectors");
    jest.dontMock("ee/selectors/featureFlagsSelectors");
  });

  it("should_registerTheCategory_when_superuserOnSelfHostedSingleOrg", () => {
    const slugs = registeredSlugs(SELF_HOSTED_ADMIN);

    expect(slugs).toContain(ACCOUNT_RECOVERY_SLUG);
    // The page comes from the real list, next to another superuser page.
    expect(slugs).toContain("support");
  });

  it.each([
    ["the user is not a superuser", { isSuperUser: false }],
    ["the instance is on cloud hosting", { cloudHosting: true }],
    ["the instance is multi-org", { multiOrg: true }],
  ])("should_notRegisterTheCategory_when %s", (_name, change) => {
    const slugs = registeredSlugs({ ...SELF_HOSTED_ADMIN, ...change });

    expect(slugs).not.toContain(ACCOUNT_RECOVERY_SLUG);
    // The profile category is registered for everyone.
    expect(slugs).toContain("profile");
  });
});
