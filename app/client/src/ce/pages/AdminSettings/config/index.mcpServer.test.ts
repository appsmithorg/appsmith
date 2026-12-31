import type { Category } from "ee/pages/AdminSettings/config/types";

/**
 * Loads the real `ce/pages/AdminSettings/config` module, which registers the
 * admin settings categories when it loads, and returns the registered ones.
 */
function registeredCategories(state: {
  multiOrg: boolean;
  mcpEnabled: boolean;
}): Category[] {
  let categories: Category[] = [];

  jest.isolateModules(() => {
    jest.doMock("selectors/usersSelectors", () => ({
      ...jest.requireActual("selectors/usersSelectors"),
      getCurrentUser: () => ({
        email: "person@example.com",
        isSuperUser: true,
        isConfigurable: true,
      }),
    }));
    jest.doMock("ee/selectors/featureFlagsSelectors", () => ({
      ...jest.requireActual("ee/selectors/featureFlagsSelectors"),
      selectFeatureFlags: () => ({
        license_multi_org_enabled: state.multiOrg,
      }),
    }));
    jest.doMock("ee/selectors/organizationSelectors", () => ({
      ...jest.requireActual("ee/selectors/organizationSelectors"),
      getIsMcpEnabled: () => state.mcpEnabled,
    }));

    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const ConfigFactory = require("ce/pages/AdminSettings/config").default;

    categories = [...ConfigFactory.categories];
  });

  return categories;
}

const bySlug = (categories: Category[], slug: string) =>
  categories.find((category) => category.slug === slug);

describe("MCP category registration", () => {
  afterEach(() => {
    jest.resetModules();
    jest.dontMock("selectors/usersSelectors");
    jest.dontMock("ee/selectors/featureFlagsSelectors");
    jest.dontMock("ee/selectors/organizationSelectors");
  });

  it.each([true, false])(
    "should_listMcpKeysOnlyWhenMcpIsOnAtLoad_when mcpEnabled is %s",
    (mcpEnabled) => {
      const categories = registeredCategories({ multiOrg: true, mcpEnabled });

      expect(Boolean(bySlug(categories, "mcp-keys"))).toBe(mcpEnabled);
      expect(bySlug(categories, "mcp-server")).toBeDefined();
    },
  );

  // MCP keys is listed only at load, so saving the MCP Server setting must reload the page.
  it("should_refreshAfterSave_when_multiOrg", () => {
    const mcpServer = bySlug(
      registeredCategories({ multiOrg: true, mcpEnabled: false }),
      "mcp-server",
    );

    expect(mcpServer?.needsRefresh).toBe(true);
    expect(mcpServer?.needsRestart).toBeFalsy();
  });

  // The restart already reloads the page. A refresh as well would reload before the restart starts.
  it("should_restartWithoutRefreshAfterSave_when_singleOrg", () => {
    const mcpServer = bySlug(
      registeredCategories({ multiOrg: false, mcpEnabled: false }),
      "mcp-server",
    );

    expect(mcpServer?.needsRestart).toBe(true);
    expect(mcpServer?.needsRefresh).toBeFalsy();
  });
});
