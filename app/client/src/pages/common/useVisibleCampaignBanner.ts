import { useSelector } from "react-redux";
import { useRouteMatch } from "react-router-dom";
import type { CampaignBannerData } from "entities/CampaignBanner";
import { getCampaignBannerToShow } from "selectors/campaignBannerSelectors";

/** True only on `/applications` itself, not on the routes below it. */
export function useIsHomePage(): boolean {
  return Boolean(useRouteMatch("/applications")?.isExact);
}

/**
 * The campaign banner to render, or `undefined`. Campaign banners show only on
 * the home page.
 */
export function useVisibleCampaignBanner(): CampaignBannerData | undefined {
  const banner = useSelector(getCampaignBannerToShow);
  const isHomePage = useIsHomePage();

  return isHomePage ? banner : undefined;
}
