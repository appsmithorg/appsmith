import type { CampaignBannerData } from "entities/CampaignBanner";
import {
  dismissCampaignBanner,
  fetchCampaignBannersSuccess,
} from "actions/campaignBannerActions";
import reducer from "./campaignBannersReducer";

const banner = (key: string): CampaignBannerData => ({ key, title: key });

describe("campaignBannersReducer", () => {
  it("has an empty initial state", () => {
    expect(reducer(undefined, { type: "@@INIT", payload: undefined })).toEqual({
      banners: [],
      dismissedKeys: [],
    });
  });

  it("replaces banners on success", () => {
    const banners = [banner("a"), banner("b")];
    const state = reducer(
      { banners: [banner("old")], dismissedKeys: [] },
      fetchCampaignBannersSuccess({ banners, dismissedKeys: [] }),
    );

    expect(state.banners).toEqual(banners);
  });

  it("keeps earlier dismissals on success without duplicates", () => {
    const state = reducer(
      { banners: [], dismissedKeys: ["a"] },
      fetchCampaignBannersSuccess({
        banners: [],
        dismissedKeys: ["b", "a"],
      }),
    );

    expect(state.dismissedKeys).toEqual(["a", "b"]);
  });

  it("adds a dismissed key once", () => {
    const action = dismissCampaignBanner({ key: "a" });
    const once = reducer(undefined, action);
    const twice = reducer(once, action);

    expect(twice.dismissedKeys).toEqual(["a"]);
  });
});
