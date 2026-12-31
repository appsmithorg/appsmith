import { createReducer } from "utils/ReducerUtils";
import type { ReduxAction } from "actions/ReduxActionTypes";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import type { CampaignBannerData } from "entities/CampaignBanner";
import type {
  DismissCampaignBannerPayload,
  FetchCampaignBannersSuccessPayload,
} from "actions/campaignBannerActions";

export interface CampaignBannersReduxState {
  banners: CampaignBannerData[];
  dismissedKeys: string[];
}

const initialState: CampaignBannersReduxState = {
  banners: [],
  dismissedKeys: [],
};

const campaignBannersReducer = createReducer(initialState, {
  [ReduxActionTypes.FETCH_CAMPAIGN_BANNERS_SUCCESS]: (
    state: CampaignBannersReduxState,
    action: ReduxAction<FetchCampaignBannersSuccessPayload>,
  ) => ({
    banners: action.payload.banners,
    dismissedKeys: Array.from(
      new Set([...state.dismissedKeys, ...action.payload.dismissedKeys]),
    ),
  }),
  [ReduxActionTypes.DISMISS_CAMPAIGN_BANNER]: (
    state: CampaignBannersReduxState,
    action: ReduxAction<DismissCampaignBannerPayload>,
  ) =>
    state.dismissedKeys.includes(action.payload.key)
      ? state
      : {
          ...state,
          dismissedKeys: [...state.dismissedKeys, action.payload.key],
        },
});

export default campaignBannersReducer;
