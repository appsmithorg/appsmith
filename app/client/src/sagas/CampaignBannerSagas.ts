import log from "loglevel";
import { call, put, select, takeEvery, takeLatest } from "redux-saga/effects";
import type { ReduxAction } from "actions/ReduxActionTypes";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import CampaignBannerApi from "api/CampaignBannerApi";
import type { CampaignBannerData } from "entities/CampaignBanner";
import type { ApiResponse } from "api/ApiResponses";
import { validateResponse } from "sagas/ErrorSagas";
import { getCurrentUser } from "selectors/usersSelectors";
import {
  fetchCampaignBannersSuccess,
  type DismissCampaignBannerPayload,
} from "actions/campaignBannerActions";
import {
  getDismissedCampaignBannerKeys,
  persistDismissedCampaignBannerKey,
} from "utils/campaignBannerStorage";

const DISMISS_FOREVER = "FOREVER";

const hasText = (value: unknown): boolean =>
  typeof value === "string" && value.trim().length > 0;

export function* fetchCampaignBannersSaga() {
  try {
    const response: ApiResponse<CampaignBannerData[]> = yield call(
      CampaignBannerApi.fetchBanners,
    );
    const isValidResponse: boolean = yield validateResponse(response, false);

    if (!isValidResponse) return;

    const banners = (Array.isArray(response.data) ? response.data : []).filter(
      (banner): banner is CampaignBannerData =>
        !!banner &&
        hasText(banner.key) &&
        (hasText(banner.title) || hasText(banner.body)),
    );
    const user: ReturnType<typeof getCurrentUser> =
      yield select(getCurrentUser);
    const dismissedKeys: string[] = user?.email
      ? yield call(getDismissedCampaignBannerKeys, user.email)
      : [];

    yield put(fetchCampaignBannersSuccess({ banners, dismissedKeys }));
  } catch (error) {
    // A failed fetch shows no toast. Banners that are already loaded stay.
    log.error("Failed to fetch campaign banners", error);
  }
}

export function* dismissCampaignBannerSaga(
  action: ReduxAction<DismissCampaignBannerPayload>,
) {
  const { dismissMode, key } = action.payload;

  if (dismissMode !== DISMISS_FOREVER) return;

  const user: ReturnType<typeof getCurrentUser> = yield select(getCurrentUser);

  if (user?.email) {
    yield call(persistDismissedCampaignBannerKey, user.email, key);
  }
}

export default function* campaignBannerSagasListener() {
  yield takeLatest(
    ReduxActionTypes.FETCH_CAMPAIGN_BANNERS_INIT,
    fetchCampaignBannersSaga,
  );
  yield takeEvery(
    ReduxActionTypes.DISMISS_CAMPAIGN_BANNER,
    dismissCampaignBannerSaga,
  );
}
