import React from "react";
import { renderHook } from "@testing-library/react-hooks";
import { Provider } from "react-redux";
import { MemoryRouter } from "react-router-dom";
import configureStore from "redux-mock-store";

import type { CampaignBannerData } from "entities/CampaignBanner";
import { getCampaignBannerToShow } from "selectors/campaignBannerSelectors";
import { useVisibleCampaignBanner } from "./useVisibleCampaignBanner";

jest.mock("selectors/campaignBannerSelectors", () => ({
  getCampaignBannerToShow: jest.fn(),
}));

const mockGetBanner = getCampaignBannerToShow as unknown as jest.Mock;
const mockStore = configureStore([]);
const banner: CampaignBannerData = { key: "a" };

const renderOn = (route: string) =>
  renderHook(() => useVisibleCampaignBanner(), {
    wrapper: ({ children }: { children: React.ReactNode }) => (
      <Provider store={mockStore({})}>
        <MemoryRouter initialEntries={[route]}>{children}</MemoryRouter>
      </Provider>
    ),
  });

describe("useVisibleCampaignBanner", () => {
  beforeEach(() => {
    mockGetBanner.mockReset();
    mockGetBanner.mockReturnValue(banner);
  });

  it("returns the selected banner on /applications", () => {
    expect(renderOn("/applications").result.current).toBe(banner);
  });

  it.each(["/applications/123", "/license", "/settings/general"])(
    "returns undefined on %s",
    (route) => {
      expect(renderOn(route).result.current).toBeUndefined();
    },
  );
});
