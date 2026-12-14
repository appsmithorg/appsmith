import type { DefaultRootState } from "react-redux";
import type { CampaignBannerData } from "entities/CampaignBanner";
import { shouldShowLicenseBanner } from "ee/selectors/organizationSelectors";
import { getShouldShowBaseUrlMissingBanner } from "selectors/usersSelectors";

/**
 * Picks the first campaign banner that is not dismissed. While the license or
 * base-URL bar is due, only a banner with tone `CRITICAL` can show. While the
 * base-URL bar is due, a banner that cannot be closed (`dismissMode` `NONE`)
 * does not show either, because it would hide that warning for good. Returns an
 * element of the stored list, so the result is referentially stable.
 */
export const getCampaignBannerToShow = (
  state: DefaultRootState,
): CampaignBannerData | undefined => {
  const slice = state.ui?.campaignBanners;

  if (!slice) return undefined;

  const baseUrlBarDue = getShouldShowBaseUrlMissingBanner(state);
  const builtInBarDue = baseUrlBarDue || shouldShowLicenseBanner(state);

  return slice.banners.find(
    (banner) =>
      !slice.dismissedKeys.includes(banner.key) &&
      (!builtInBarDue || banner.tone === "CRITICAL") &&
      !(baseUrlBarDue && banner.dismissMode === "NONE"),
  );
};
