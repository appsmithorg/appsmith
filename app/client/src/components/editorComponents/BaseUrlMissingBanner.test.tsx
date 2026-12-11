import React from "react";
import { render, screen } from "@testing-library/react";
import "@testing-library/jest-dom";
import { Provider } from "react-redux";
import configureStore from "redux-mock-store";
import { ThemeProvider } from "styled-components";
import { BrowserRouter as Router } from "react-router-dom";
import { lightTheme } from "selectors/themeSelectors";
import { fireEvent, render as renderWithTestUtils } from "test/testUtils";
import { testStore } from "store";
import type { CampaignBannerData } from "entities/CampaignBanner";
import { DefaultCurrentUserDetails } from "constants/userConstants";
import PageHeader from "pages/common/PageHeader";
import BaseUrlMissingBanner from "./BaseUrlMissingBanner";

jest.mock("pages/common/SearchBar/EntitySearchBar", () => ({
  __esModule: true,
  default: () => null,
}));

const mockStore = configureStore([]);

const storeWith = (currentUser: object | null, orgConfig?: object) =>
  mockStore({
    ui: { users: { currentUser } },
    organization: orgConfig ? { organizationConfiguration: orgConfig } : {},
  });

const renderBanner = (currentUser: object | null, orgConfig?: object) =>
  render(
    <Provider store={storeWith(currentUser, orgConfig)}>
      <ThemeProvider theme={lightTheme}>
        <Router>
          <BaseUrlMissingBanner />
        </Router>
      </ThemeProvider>
    </Provider>,
  );

const SUPER_ADMIN = {
  isSuperUser: true,
  adminSettingsVisible: true,
};

describe("BaseUrlMissingBanner — GHSA-j9gf-vw2f-9hrw", () => {
  it("renders for super-user with admin settings visible and unhealthy org config", () => {
    renderBanner(SUPER_ADMIN, { instanceBaseUrlConfigurationHealthy: false });

    expect(
      screen.getByTestId("t--base-url-missing-banner"),
    ).toBeInTheDocument();
    expect(screen.getByText(/Email delivery is disabled/i)).toBeInTheDocument();
  });

  it("does not render when org config is healthy", () => {
    const { container } = renderBanner(SUPER_ADMIN, {
      instanceBaseUrlConfigurationHealthy: true,
    });

    expect(container.firstChild).toBeNull();
  });

  it("does not render for non-super-user", () => {
    const { container } = renderBanner(
      { isSuperUser: false, adminSettingsVisible: true },
      { instanceBaseUrlConfigurationHealthy: false },
    );

    expect(container.firstChild).toBeNull();
  });

  it("does not render when admin settings hidden (RBAC / license guard)", () => {
    const { container } = renderBanner(
      { isSuperUser: true, adminSettingsVisible: false },
      { instanceBaseUrlConfigurationHealthy: false },
    );

    expect(container.firstChild).toBeNull();
  });

  // Rolling-deploy safety: org config without the new field. Banner must stay
  // hidden, not flip on as a false positive.
  it("does not render when health field is missing from org config (rolling deploy)", () => {
    const { container } = renderBanner(SUPER_ADMIN, {});

    expect(container.firstChild).toBeNull();
  });

  it("does not render when org config is missing entirely", () => {
    const { container } = renderBanner(SUPER_ADMIN);

    expect(container.firstChild).toBeNull();
  });
});

describe("BaseUrlMissingBanner and campaign banner", () => {
  const CAMPAIGN_BANNER = "t--campaign-banner";
  const BASE_URL_BANNER = "t--base-url-missing-banner";
  const critical: CampaignBannerData = {
    key: "a",
    title: "Critical",
    tone: "CRITICAL",
  };

  const renderPageHeader = (url: string, banners: CampaignBannerData[]) => {
    const base = testStore({}).getState();
    const store = testStore({
      ...base,
      organization: {
        ...base.organization,
        organizationConfiguration: {
          ...base.organization.organizationConfiguration,
          instanceBaseUrlConfigurationHealthy: false,
        },
      },
      ui: {
        ...base.ui,
        users: {
          ...base.ui.users,
          currentUser: { ...DefaultCurrentUserDetails, ...SUPER_ADMIN },
        },
        campaignBanners: { banners, dismissedKeys: [] },
      },
    });

    return renderWithTestUtils(
      <Provider store={store}>
        <PageHeader />
      </Provider>,
      { url },
    );
  };

  it("shows the base-URL bar when there is no campaign banner", () => {
    renderPageHeader("/applications", []);

    expect(screen.getByTestId(BASE_URL_BANNER)).toBeInTheDocument();
    expect(screen.queryByTestId(CAMPAIGN_BANNER)).not.toBeInTheDocument();
  });

  it("hides the base-URL bar behind a CRITICAL campaign banner", () => {
    renderPageHeader("/applications", [critical]);

    expect(screen.getByTestId(CAMPAIGN_BANNER)).toBeInTheDocument();
    expect(screen.queryByTestId(BASE_URL_BANNER)).not.toBeInTheDocument();
    expect(screen.queryByTestId("t--billing-banner")).not.toBeInTheDocument();
  });

  it("keeps the base-URL bar before a non-critical campaign banner", () => {
    renderPageHeader("/applications", [{ ...critical, tone: "WARNING" }]);

    expect(screen.getByTestId(BASE_URL_BANNER)).toBeInTheDocument();
    expect(screen.queryByTestId(CAMPAIGN_BANNER)).not.toBeInTheDocument();
  });

  it("keeps the base-URL bar before a CRITICAL campaign banner that cannot be closed", () => {
    renderPageHeader("/applications", [{ ...critical, dismissMode: "NONE" }]);

    expect(screen.getByTestId(BASE_URL_BANNER)).toBeInTheDocument();
    expect(screen.queryByTestId(CAMPAIGN_BANNER)).not.toBeInTheDocument();
  });

  it("shows the base-URL bar again after the campaign banner is closed", () => {
    renderPageHeader("/applications", [critical]);
    expect(screen.queryByTestId(BASE_URL_BANNER)).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Close" }));

    expect(screen.getByTestId(BASE_URL_BANNER)).toBeVisible();
    expect(screen.queryByTestId(CAMPAIGN_BANNER)).not.toBeInTheDocument();
  });

  it("keeps the base-URL bar on other routes", () => {
    renderPageHeader("/license", [critical]);

    expect(screen.getByTestId(BASE_URL_BANNER)).toBeInTheDocument();
    expect(screen.queryByTestId(CAMPAIGN_BANNER)).not.toBeInTheDocument();
  });
});
