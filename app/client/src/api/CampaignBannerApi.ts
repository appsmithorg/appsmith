import type { AxiosPromise } from "axios";
import Api from "api/Api";
import type { ApiResponse } from "api/ApiResponses";
import type { CampaignBannerData } from "entities/CampaignBanner";

class CampaignBannerApi extends Api {
  static url = "v1/banners";

  static async fetchBanners(): Promise<
    AxiosPromise<ApiResponse<CampaignBannerData[]>>
  > {
    return Api.get(CampaignBannerApi.url);
  }
}

export default CampaignBannerApi;
