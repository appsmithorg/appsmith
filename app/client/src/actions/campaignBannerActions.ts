import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import type { CampaignBannerData } from "entities/CampaignBanner";

export interface FetchCampaignBannersSuccessPayload {
  banners: CampaignBannerData[];
  dismissedKeys: string[];
}

export interface DismissCampaignBannerPayload {
  key: string;
  dismissMode?: string | null;
}

export const fetchCampaignBanners = () => ({
  type: ReduxActionTypes.FETCH_CAMPAIGN_BANNERS_INIT,
});

export const fetchCampaignBannersSuccess = (
  payload: FetchCampaignBannersSuccessPayload,
) => ({
  type: ReduxActionTypes.FETCH_CAMPAIGN_BANNERS_SUCCESS,
  payload,
});

export const dismissCampaignBanner = (
  payload: DismissCampaignBannerPayload,
) => ({
  type: ReduxActionTypes.DISMISS_CAMPAIGN_BANNER,
  payload,
});
