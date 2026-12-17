import React from "react";
import { render, screen } from "@testing-library/react";
import "@testing-library/jest-dom";
import { Provider } from "react-redux";
import type { DefaultRootState } from "react-redux";
import configureStore from "redux-mock-store";
import { ThemeProvider } from "styled-components";
import { lightTheme } from "selectors/themeSelectors";
import { getIDETestState } from "test/factories/AppIDEFactoryUtils";
import type { Datasource, DatasourceStorage } from "entities/Datasource";
import { PluginPackageName, PluginType } from "entities/Plugin";
import type { Plugin } from "entities/Plugin";
import {
  DATASOURCE_CONFIGURATION_INVALID,
  createMessage,
} from "ee/constants/messages";
import DatasourceInvalidsCallout from "./DatasourceInvalidsCallout";
import { getDatasourceViewEnvironmentId } from "./datasourceViewEnvironment";

const mockStore = configureStore([]);

const PLUGIN_ID = "plugin-1";
const CURRENT_ENV_ID = "env-current";
const DEFAULT_ENV_ID = "env-default";

// CE returns the same ID for the current and the default environment. Distinct
// IDs make these tests fail when the callout reads the wrong one.
jest.mock("ee/selectors/environmentSelectors", () => ({
  ...jest.requireActual("ee/selectors/environmentSelectors"),
  getCurrentEnvironmentId: () => "env-current",
}));

jest.mock("ee/api/ApiUtils", () => ({
  ...jest.requireActual("ee/api/ApiUtils"),
  getDefaultEnvId: () => "env-default",
}));

const buildState = (pluginType: PluginType): DefaultRootState => {
  const baseState = getIDETestState({
    featureFlags: { release_datasource_environments_enabled: true },
  });

  return {
    ...baseState,
    entities: {
      ...baseState.entities,
      plugins: {
        ...baseState.entities.plugins,
        list: [
          {
            id: PLUGIN_ID,
            name: "Test plugin",
            type: pluginType,
            packageName: PluginPackageName.POSTGRES,
            uiComponent: "DbEditorForm",
            datasourceComponent: "AutoForm",
            templates: {},
            requiresDatasource: true,
          } as Plugin,
        ],
      },
    },
  };
};

const buildStorage = (
  environmentId: string,
  invalids: string[],
): DatasourceStorage => ({
  datasourceId: "datasource-1",
  environmentId,
  datasourceConfiguration: { url: "" },
  isValid: invalids.length === 0,
  invalids,
});

const buildDatasource = (
  datasourceStorages: Record<string, DatasourceStorage>,
): Datasource =>
  ({
    id: "datasource-1",
    name: "Lambda",
    pluginId: PLUGIN_ID,
    workspaceId: "workspace-1",
    datasourceStorages,
  }) as Datasource;

const renderCallout = (state: DefaultRootState, datasource: Datasource) =>
  render(
    <Provider store={mockStore(state)}>
      <ThemeProvider theme={lightTheme}>
        <DatasourceInvalidsCallout datasource={datasource} />
      </ThemeProvider>
    </Provider>,
  );

describe("DatasourceInvalidsCallout", () => {
  it.each([
    ["current", "with", PluginType.DB, CURRENT_ENV_ID],
    ["default", "without", PluginType.REMOTE, DEFAULT_ENV_ID],
  ])(
    "uses the %s environment for a plugin %s environment support",
    (_environment, _support, pluginType, expectedEnvId) => {
      const state = buildState(pluginType);

      expect(getDatasourceViewEnvironmentId(state, PLUGIN_ID)).toBe(
        expectedEnvId,
      );

      renderCallout(
        state,
        buildDatasource({
          [DEFAULT_ENV_ID]: buildStorage(DEFAULT_ENV_ID, [
            `Error in ${DEFAULT_ENV_ID}`,
          ]),
          [CURRENT_ENV_ID]: buildStorage(CURRENT_ENV_ID, [
            `Error in ${CURRENT_ENV_ID}`,
          ]),
        }),
      );

      expect(
        screen.getAllByRole("listitem").map((item) => item.textContent),
      ).toEqual([`Error in ${expectedEnvId}`]);
    },
  );

  it("shows every validation error of the storage", () => {
    renderCallout(
      buildState(PluginType.DB),
      buildDatasource({
        [CURRENT_ENV_ID]: buildStorage(CURRENT_ENV_ID, [
          "Missing AWS access key",
          "Missing AWS region",
        ]),
      }),
    );

    expect(
      screen.getByTestId("t--datasource-invalids-callout"),
    ).toBeInTheDocument();
    expect(
      screen.getByText(createMessage(DATASOURCE_CONFIGURATION_INVALID)),
    ).toBeInTheDocument();
    expect(screen.getByText("Missing AWS access key")).toBeInTheDocument();
    expect(screen.getByText("Missing AWS region")).toBeInTheDocument();
  });

  it("renders nothing when only another environment has validation errors", () => {
    renderCallout(
      buildState(PluginType.DB),
      buildDatasource({
        [DEFAULT_ENV_ID]: buildStorage(DEFAULT_ENV_ID, ["Missing AWS region"]),
        [CURRENT_ENV_ID]: buildStorage(CURRENT_ENV_ID, []),
      }),
    );

    expect(
      screen.queryByTestId("t--datasource-invalids-callout"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing when the storage has no validation errors", () => {
    const storage = buildStorage(CURRENT_ENV_ID, []);

    delete storage.invalids;

    renderCallout(
      buildState(PluginType.DB),
      buildDatasource({ [CURRENT_ENV_ID]: storage }),
    );

    expect(
      screen.queryByTestId("t--datasource-invalids-callout"),
    ).not.toBeInTheDocument();
  });
});
