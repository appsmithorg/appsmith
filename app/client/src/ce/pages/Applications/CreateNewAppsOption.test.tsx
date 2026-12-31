import "@testing-library/jest-dom/extend-expect";
import React from "react";
import { render, screen } from "@testing-library/react";
import { Provider } from "react-redux";
import configureStore from "redux-mock-store";
import { lightTheme } from "selectors/themeSelectors";
import { ThemeProvider } from "styled-components";
import CreateNewAppsOption from "./CreateNewAppsOption";
import { BrowserRouter as Router } from "react-router-dom";
import { unitTestBaseMockStore } from "layoutSystems/common/dropTarget/unitTestUtils";
import { useIsMobileDevice } from "utils/hooks/useDeviceDetect";

jest.mock("selectors/gitModSelectors", () => ({
  selectCombinedPreviewMode: jest.fn(() => false),
}));

jest.mock("utils/hooks/useDeviceDetect", () => ({
  ...jest.requireActual("utils/hooks/useDeviceDetect"),
  useIsMobileDevice: jest.fn(),
}));

const mockIsMobile = useIsMobileDevice as unknown as jest.Mock;

const defaultStoreState = {
  ...unitTestBaseMockStore,
  organization: {
    organizationConfiguration: {},
  },
  entities: {
    ...unitTestBaseMockStore.entities,
    plugins: {
      list: [],
      upcomingPlugins: {
        list: [],
        loading: false,
      },
    },
    datasources: {
      list: [],
      mockDatasourceList: [],
    },
  },
  ui: {
    ...unitTestBaseMockStore.ui,
    selectedWorkspace: {
      ...unitTestBaseMockStore.ui.selectedWorkspace,
      applications: [unitTestBaseMockStore.ui.applications.currentApplication],
    },
    debugger: {
      isOpen: false,
    },
    editor: {
      loadingStates: {},
      isProtectedMode: true,
      zoomLevel: 1,
    },
    gitSync: {
      globalGitConfig: {},
      branches: [],
      localGitConfig: {},
      disconnectingGitApp: {},
    },
    users: {
      loadingStates: {},
      list: [],
      users: [],
      error: "",
      currentUser: {},
      featureFlag: {
        data: {},
        isFetched: true,
        overriddenFlags: {},
      },
      productAlert: {
        config: {},
      },
    },
    pluginActionEditor: {
      isCreating: false,
      isRunning: {},
      isSaving: {},
      isDeleting: {},
      isDirty: {},
      extraformData: {},
      selectedConfigTabIndex: 0,
      debugger: {
        open: false,
      },
    },
  },
};
const mockStore = configureStore([]);

describe("CreateNewAppsOption", () => {
  // TODO: Fix this the next time the file is edited
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  let store: any;

  it("Should not render skip button if no application is present", () => {
    store = mockStore(defaultStoreState);

    render(
      <Provider store={store}>
        <ThemeProvider theme={lightTheme}>
          <Router>
            <CreateNewAppsOption currentApplicationIdForCreateNewApp="test" />
          </Router>
        </ThemeProvider>
      </Provider>,
    );

    const button = screen.queryAllByTestId("t--create-new-app-option-skip");

    // Check that the skip button to be absent in the document
    expect(button).toHaveLength(0);
  });

  it("Should render skip button if application is present", () => {
    render(
      <Provider store={store}>
        <ThemeProvider theme={lightTheme}>
          <Router>
            <CreateNewAppsOption currentApplicationIdForCreateNewApp="659d2e15d0cbfb0c5e0a7428" />
          </Router>
        </ThemeProvider>
      </Provider>,
    );

    const button = screen.queryAllByTestId("t--create-new-app-option-skip");

    // Check that the skip button to be present in the document
    expect(button).toHaveLength(1);
  });

  it.each([
    ["a campaign banner on desktop", 1, false, 40],
    ["a campaign banner on mobile", 1, true, 70],
    ["the header only, without a banner, on desktop", 0, false, 0],
    ["the header only, without a banner, on mobile", 0, true, 0],
  ])("starts below %s", (_name, bannerCount, isMobile, bannerHeight) => {
    mockIsMobile.mockReturnValue(isMobile);
    window.history.pushState({}, "", "/applications");

    render(
      <Provider
        store={mockStore({
          ...defaultStoreState,
          ui: {
            ...defaultStoreState.ui,
            campaignBanners: {
              banners: [{ key: "a", title: "Title" }].slice(0, bannerCount),
              dismissedKeys: [],
            },
          },
        })}
      >
        <ThemeProvider theme={lightTheme}>
          <Router>
            <CreateNewAppsOption currentApplicationIdForCreateNewApp="test" />
          </Router>
        </ThemeProvider>
      </Provider>,
    );

    const navigation = screen.getByTestId(
      "t--create-new-app-option-goback",
    ).parentElement;
    const start = `${lightTheme.homePage.header + bannerHeight}px`;

    expect(navigation).toHaveStyle({ position: "sticky", top: start });
    expect(navigation?.parentElement).toHaveStyle({ marginTop: start });
  });

  afterAll(() => {
    jest.clearAllMocks();
    store.clearActions();
  });
});
