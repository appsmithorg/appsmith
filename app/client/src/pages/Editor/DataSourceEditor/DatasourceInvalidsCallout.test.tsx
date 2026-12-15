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
import { getDefaultEnvId } from "ee/api/ApiUtils";
import { getCurrentEnvironmentId } from "ee/selectors/environmentSelectors";
import {
  DATASOURCE_CONFIGURATION_INVALID,
  createMessage,
} from "ee/constants/messages";
import DatasourceInvalidsCallout from "./DatasourceInvalidsCallout";
import { getDatasourceViewEnvironmentId } from "./datasourceViewEnvironment";

const mockStore = configureStore([]);

const PLUGIN_ID = "plugin-1";
const CURRENT_ENV_ID = "env-staging";
const OTHER_ENV_ID = "env-other";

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
    // Read by the EE environment selectors; CE state has no environments slice
    environments: {
      data: [],
      currentEnvironmentDetails: { id: CURRENT_ENV_ID, name: "staging" },
    },
  } as unknown as DefaultRootState;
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
  it("uses the current environment for a plugin with environment support", () => {
    const state = buildState(PluginType.DB);

    // In EE the current environment (CURRENT_ENV_ID) differs from the default
    // one, so a helper that always returned the default would fail here
    expect(getDatasourceViewEnvironmentId(state, PLUGIN_ID)).toBe(
      getCurrentEnvironmentId(state),
    );
  });

  it("shows every validation error of the current environment's storage", () => {
    const state = buildState(PluginType.DB);
    const viewEnvId = getCurrentEnvironmentId(state);

    renderCallout(
      state,
      buildDatasource({
        [viewEnvId]: buildStorage(viewEnvId, [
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

  it("does not show the validation errors of another environment", () => {
    const state = buildState(PluginType.DB);
    const viewEnvId = getCurrentEnvironmentId(state);

    expect(viewEnvId).not.toBe(OTHER_ENV_ID);

    renderCallout(
      state,
      // The other environment comes first, so a callout that read the first
      // storage instead of the view environment's storage would show its error
      buildDatasource({
        [OTHER_ENV_ID]: buildStorage(OTHER_ENV_ID, ["Missing AWS region"]),
        [viewEnvId]: buildStorage(viewEnvId, []),
      }),
    );

    expect(
      screen.queryByTestId("t--datasource-invalids-callout"),
    ).not.toBeInTheDocument();
  });

  it("uses the default environment for a plugin without environment support", () => {
    const state = buildState(PluginType.REMOTE);
    const viewEnvId = getDatasourceViewEnvironmentId(state, PLUGIN_ID);

    expect(viewEnvId).toBe(getDefaultEnvId());

    renderCallout(
      state,
      buildDatasource({
        [viewEnvId]: buildStorage(viewEnvId, ["Missing AWS access key"]),
      }),
    );

    expect(screen.getByText("Missing AWS access key")).toBeInTheDocument();
  });

  it("renders nothing when the storage has no validation errors", () => {
    const state = buildState(PluginType.DB);
    const viewEnvId = getCurrentEnvironmentId(state);
    const storage = buildStorage(viewEnvId, []);

    delete storage.invalids;

    renderCallout(state, buildDatasource({ [viewEnvId]: storage }));

    expect(
      screen.queryByTestId("t--datasource-invalids-callout"),
    ).not.toBeInTheDocument();
  });
});
