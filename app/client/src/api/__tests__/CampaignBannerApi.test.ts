import Api from "api/Api";
import CampaignBannerApi from "api/CampaignBannerApi";

jest.mock("api/Api", () => ({
  __esModule: true,
  default: class Api {
    static get = jest.fn();
  },
}));

describe("CampaignBannerApi", () => {
  it("gets the banners from the server endpoint", async () => {
    const response = { responseMeta: { success: true }, data: [] };

    (Api.get as jest.Mock).mockResolvedValue(response);

    expect(await CampaignBannerApi.fetchBanners()).toBe(response);
    expect(Api.get).toHaveBeenCalledWith("v1/banners");
  });
});
