import type { DefaultRootState } from "react-redux";
import type { CampaignBannerData } from "entities/CampaignBanner";
import { shouldShowLicenseBanner } from "ee/selectors/organizationSelectors";
import { getShouldShowBaseUrlMissingBanner } from "selectors/usersSelectors";
import { getCampaignBannerToShow } from "./campaignBannerSelectors";

jest.mock("ee/selectors/organizationSelectors", () => ({
  ...jest.requireActual("ee/selectors/organizationSelectors"),
  shouldShowLicenseBanner: jest.fn(),
}));
jest.mock("selectors/usersSelectors", () => ({
  ...jest.requireActual("selectors/usersSelectors"),
  getShouldShowBaseUrlMissingBanner: jest.fn(),
}));

const mockLicenseBanner = shouldShowLicenseBanner as unknown as jest.Mock;
const mockBaseUrlBanner =
  getShouldShowBaseUrlMissingBanner as unknown as jest.Mock;

const banner = (key: string, tone?: string | null): CampaignBannerData => ({
  key,
  tone,
});

const stateWith = (
  banners: CampaignBannerData[],
  dismissedKeys: string[] = [],
): DefaultRootState =>
  ({
    ui: { campaignBanners: { banners, dismissedKeys } },
  }) as unknown as DefaultRootState;

describe("getCampaignBannerToShow", () => {
  beforeEach(() => {
    mockLicenseBanner.mockReset();
    mockBaseUrlBanner.mockReset();
    mockLicenseBanner.mockReturnValue(false);
    mockBaseUrlBanner.mockReturnValue(false);
  });

  it("returns undefined when there are no banners", () => {
    expect(getCampaignBannerToShow(stateWith([]))).toBeUndefined();
  });

  it("returns undefined when the slice is missing", () => {
    expect(
      getCampaignBannerToShow({ ui: {} } as unknown as DefaultRootState),
    ).toBeUndefined();
  });

  it("returns the first banner", () => {
    const a = banner("a");
    const b = banner("b");

    expect(getCampaignBannerToShow(stateWith([a, b]))).toBe(a);
  });

  it("skips a dismissed banner", () => {
    const a = banner("a");
    const b = banner("b");

    expect(getCampaignBannerToShow(stateWith([a, b], ["a"]))).toBe(b);
    expect(getCampaignBannerToShow(stateWith([a, b], ["a", "b"]))).toBe(
      undefined,
    );
  });

  it("keeps only a CRITICAL banner when the license bar is due", () => {
    mockLicenseBanner.mockReturnValue(true);
    const a = banner("a", "INFO");
    const b = banner("b", "CRITICAL");

    expect(getCampaignBannerToShow(stateWith([a, b]))).toBe(b);
  });

  it("keeps only a CRITICAL banner when the base-URL bar is due", () => {
    mockBaseUrlBanner.mockReturnValue(true);
    const a = banner("a", "WARNING");
    const b = banner("b", "CRITICAL");

    expect(getCampaignBannerToShow(stateWith([a, b]))).toBe(b);
    expect(getCampaignBannerToShow(stateWith([a]))).toBeUndefined();
  });

  describe("a banner that cannot be closed", () => {
    const locked: CampaignBannerData = {
      ...banner("locked", "CRITICAL"),
      dismissMode: "NONE",
    };

    it("is skipped while the base-URL bar is due", () => {
      mockBaseUrlBanner.mockReturnValue(true);
      const closable: CampaignBannerData = {
        ...banner("closable", "CRITICAL"),
        dismissMode: "FOREVER",
      };

      expect(getCampaignBannerToShow(stateWith([locked, closable]))).toBe(
        closable,
      );
      expect(getCampaignBannerToShow(stateWith([locked]))).toBeUndefined();
    });

    it("is skipped while both built-in bars are due", () => {
      mockBaseUrlBanner.mockReturnValue(true);
      mockLicenseBanner.mockReturnValue(true);

      expect(getCampaignBannerToShow(stateWith([locked]))).toBeUndefined();
    });

    it("shows while only the license bar is due", () => {
      mockLicenseBanner.mockReturnValue(true);

      expect(getCampaignBannerToShow(stateWith([locked]))).toBe(locked);
    });

    it("shows when no built-in bar is due", () => {
      const info: CampaignBannerData = { ...locked, tone: "INFO" };

      expect(getCampaignBannerToShow(stateWith([info]))).toBe(info);
    });
  });

  it.each(["critical", null, "URGENT"])(
    "does not show tone %p when a built-in bar is due",
    (tone) => {
      mockLicenseBanner.mockReturnValue(true);

      expect(
        getCampaignBannerToShow(stateWith([banner("a", tone)])),
      ).toBeUndefined();
    },
  );
});
