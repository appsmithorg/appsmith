import React from "react";
import "@testing-library/jest-dom";
import "jest-styled-components";
import { Provider } from "react-redux";
import type { AnyAction } from "redux";
import { act, fireEvent, render, screen } from "test/testUtils";
import { testStore } from "store";
import {
  dismissCampaignBanner,
  fetchCampaignBannersSuccess,
} from "actions/campaignBannerActions";
import type { CampaignBannerData } from "entities/CampaignBanner";
import {
  ANONYMOUS_USERNAME,
  DefaultCurrentUserDetails,
  type User,
} from "constants/userConstants";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import { useIsMobileDevice } from "utils/hooks/useDeviceDetect";
import CampaignBanner from "./index";

jest.mock("utils/hooks/useDeviceDetect", () => ({
  ...jest.requireActual("utils/hooks/useDeviceDetect"),
  useIsMobileDevice: jest.fn(),
}));

const mockIsMobile = useIsMobileDevice as unknown as jest.Mock;

const HOME = "/applications";
const BANNER_ID = "t--campaign-banner";
const SIGNED_IN_USER: User = {
  ...DefaultCurrentUserDetails,
  email: "user@example.com",
};

const bannerWith = (
  overrides: Partial<CampaignBannerData> = {},
): CampaignBannerData => ({ key: "a", title: "Title", ...overrides });

interface Options {
  banners?: CampaignBannerData[];
  currentUser?: User;
  url?: string;
}

const renderCampaignBanner = ({
  banners = [],
  url = HOME,
  ...rest
}: Options = {}) => {
  const currentUser = "currentUser" in rest ? rest.currentUser : SIGNED_IN_USER;
  const base = testStore({}).getState();
  const store = testStore({
    ...base,
    ui: {
      ...base.ui,
      users: { ...base.ui.users, currentUser },
      campaignBanners: { banners, dismissedKeys: [] },
    },
  });
  const dispatch = jest.spyOn(store, "dispatch");
  const view = render(
    <Provider store={store}>
      <CampaignBanner />
    </Provider>,
    { url },
  );
  const fetchCount = () =>
    dispatch.mock.calls.filter(
      ([action]) =>
        (action as unknown as AnyAction).type ===
        ReduxActionTypes.FETCH_CAMPAIGN_BANNERS_INIT,
    ).length;

  return { ...view, store, dispatch, fetchCount };
};

const goTo = (url: string) =>
  act(() => {
    window.history.pushState({}, "", url);
    window.dispatchEvent(new PopStateEvent("popstate"));
  });

describe("CampaignBanner", () => {
  beforeEach(() => {
    mockIsMobile.mockReset();
    mockIsMobile.mockReturnValue(false);
  });

  describe("fetch", () => {
    it("fetches once on the home page, also after a re-render", () => {
      const { fetchCount, store } = renderCampaignBanner();

      expect(fetchCount()).toBe(1);
      expect(screen.queryByTestId(BANNER_ID)).not.toBeInTheDocument();

      act(() => {
        store.dispatch(
          fetchCampaignBannersSuccess({
            banners: [bannerWith()],
            dismissedKeys: [],
          }),
        );
      });

      expect(screen.getByTestId(BANNER_ID)).toBeInTheDocument();
      expect(fetchCount()).toBe(1);
    });

    it("fetches again on each arrival at the home page", () => {
      const { fetchCount } = renderCampaignBanner({ url: "/license" });

      expect(fetchCount()).toBe(0);

      goTo(HOME);
      expect(fetchCount()).toBe(1);

      goTo("/license");
      expect(fetchCount()).toBe(1);

      goTo(HOME);
      expect(fetchCount()).toBe(2);
    });

    it.each<[string, User | undefined]>([
      ["undefined", undefined],
      ["anonymous", { ...SIGNED_IN_USER, email: ANONYMOUS_USERNAME }],
    ])("does not fetch while the user is %s", (_name, currentUser) => {
      const { fetchCount } = renderCampaignBanner({ currentUser });

      expect(fetchCount()).toBe(0);
    });

    it("fetches once when the user loads after the page", () => {
      const { fetchCount, store } = renderCampaignBanner({
        currentUser: undefined,
      });

      expect(fetchCount()).toBe(0);

      act(() => {
        store.dispatch({
          type: ReduxActionTypes.FETCH_USER_DETAILS_SUCCESS,
          payload: SIGNED_IN_USER,
        });
      });

      expect(fetchCount()).toBe(1);
    });

    it.each(["/license", "/applications/123"])(
      "does not fetch on %s",
      (url) => {
        const { fetchCount } = renderCampaignBanner({ url });

        expect(fetchCount()).toBe(0);
      },
    );
  });

  describe("content", () => {
    it("renders nothing without a banner", () => {
      const { container } = renderCampaignBanner();

      expect(container).toBeEmptyDOMElement();
    });

    it("renders nothing off the home page", () => {
      renderCampaignBanner({ banners: [bannerWith()], url: "/license" });
      expect(screen.queryByTestId(BANNER_ID)).not.toBeInTheDocument();

      goTo(HOME);
      expect(screen.getByTestId(BANNER_ID)).toBeInTheDocument();
    });

    it("renders the title and the formatted body", () => {
      renderCampaignBanner({
        banners: [bannerWith({ body: "a **b** [c](https://x.io)" })],
      });

      expect(screen.getByText("Title").tagName).toBe("STRONG");
      expect(screen.getByText("b").tagName).toBe("STRONG");

      const link = screen.getByRole("link", { name: "c" });

      expect(link).toHaveAttribute("href", "https://x.io");
      expect(link).toHaveAttribute("target", "_blank");
      expect(link).toHaveAttribute("rel", "noopener noreferrer");
    });

    it("keeps a hostile body as text", () => {
      const body = "<img src=x onerror=alert(1)>";
      const { container } = renderCampaignBanner({
        banners: [bannerWith({ body })],
      });

      expect(screen.getByTestId(BANNER_ID)).toHaveTextContent(body);
      expect(container.querySelector("img")).toBeNull();
    });

    it("shows the plain text on hover", () => {
      renderCampaignBanner({
        banners: [bannerWith({ body: "a **b** [c](https://x.io)" })],
      });

      const text = screen.getByTitle("Title a b c");

      expect(text).toHaveTextContent("Title a b c");
    });

    it("renders only the title when the body is null", () => {
      renderCampaignBanner({ banners: [bannerWith({ body: null })] });

      expect(screen.getByTestId(BANNER_ID)).toHaveTextContent(/^Title$/);
      expect(screen.getByTitle("Title")).toBeInTheDocument();
    });

    it.each([
      ["CRITICAL", "error"],
      ["WARNING", "warning"],
      ["SUCCESS", "success"],
      ["INFO", "info"],
      ["NEUTRAL", "info"],
      [null, "info"],
      ["OTHER", "info"],
      ["constructor", "info"],
    ])("renders tone %s as kind %s", (tone, kind) => {
      renderCampaignBanner({ banners: [bannerWith({ tone })] });

      const banner = screen.getByTestId(BANNER_ID);
      // The design system turns the kind it receives into this variable.
      const background = getComputedStyle(banner).getPropertyValue(
        "--callout-color-background",
      );

      expect(background.replace(/\s/g, "")).toBe(
        `var(--ads-v2-colors-response-${kind}-surface-default-bg)`,
      );
      // An invalid kind gets the info colour too, but no icon.
      expect(
        banner.querySelector(".ads-v2-callout__icon-container"),
      ).not.toBeEmptyDOMElement();
    });
  });

  describe("CTA", () => {
    it("renders a safe external link outside the cut text", () => {
      renderCampaignBanner({
        banners: [
          bannerWith({ ctaLabel: "Upgrade", ctaUrl: "https://x.io/up" }),
        ],
      });

      const cta = screen.getByRole("link", { name: "Upgrade" });

      expect(cta).toHaveAttribute("href", "https://x.io/up");
      expect(cta).toHaveAttribute("target", "_blank");
      expect(cta).toHaveAttribute("rel", "noopener noreferrer");
      expect(screen.getByTitle("Title")).not.toContainElement(cta);
    });

    it("cuts a long label, so it cannot reach the close button", () => {
      const ctaLabel = "Read this important announcement about your instance";

      renderCampaignBanner({
        banners: [bannerWith({ ctaLabel, ctaUrl: "https://x.io" })],
      });

      const cta = screen.getByRole("link", { name: ctaLabel });

      expect(cta).toHaveStyleRule("max-width", "40vw");
      expect(cta).toHaveStyleRule("overflow", "hidden");
      expect(cta).toHaveStyleRule("text-overflow", "ellipsis");
      expect(cta).toHaveAttribute("title", ctaLabel);
    });

    it("keeps a URL on the current domain as a full URL", () => {
      const ctaUrl = `${window.location.origin}/user/profile`;

      renderCampaignBanner({
        banners: [bannerWith({ ctaLabel: "Profile", ctaUrl })],
      });

      expect(screen.getByRole("link", { name: "Profile" })).toHaveAttribute(
        "href",
        ctaUrl,
      );
    });

    it.each<[string, Partial<CampaignBannerData>]>([
      ["a null URL", { ctaLabel: "Upgrade", ctaUrl: null }],
      ["a null label", { ctaLabel: null, ctaUrl: "https://x.io" }],
      ["a blank label", { ctaLabel: "  ", ctaUrl: "https://x.io" }],
      [
        "a javascript URL",
        { ctaLabel: "Upgrade", ctaUrl: "javascript:alert(1)" },
      ],
      ["a relative URL", { ctaLabel: "Upgrade", ctaUrl: "/local" }],
    ])("renders no CTA for %s", (_name, overrides) => {
      renderCampaignBanner({ banners: [bannerWith(overrides)] });

      expect(screen.getByTestId(BANNER_ID)).toHaveTextContent(/^Title$/);
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
    });
  });

  describe("closing", () => {
    it("has no close button for NONE", () => {
      renderCampaignBanner({ banners: [bannerWith({ dismissMode: "NONE" })] });

      expect(screen.getByTestId(BANNER_ID)).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Close" }),
      ).not.toBeInTheDocument();
    });

    it.each(["UNTIL_NEXT_LOAD", "FOREVER", "OTHER", null])(
      "has a close button for %s",
      (dismissMode) => {
        renderCampaignBanner({ banners: [bannerWith({ dismissMode })] });

        expect(
          screen.getByRole("button", { name: "Close" }),
        ).toBeInTheDocument();
      },
    );

    it("dismisses the banner and shows the next one", () => {
      const { dispatch } = renderCampaignBanner({
        banners: [
          bannerWith({ title: "First", dismissMode: "FOREVER" }),
          bannerWith({ key: "b", title: "Second" }),
        ],
      });

      const firstBanner = screen.getByTestId(BANNER_ID);

      expect(screen.getByText("First")).toBeVisible();

      fireEvent.click(screen.getByRole("button", { name: "Close" }));

      expect(dispatch).toHaveBeenCalledWith(
        dismissCampaignBanner({ key: "a", dismissMode: "FOREVER" }),
      );
      expect(screen.queryByText("First")).not.toBeInTheDocument();
      expect(screen.getByText("Second")).toBeVisible();
      // A new instance, so the closed state of the first one does not carry over.
      expect(firstBanner).not.toBeInTheDocument();
    });
  });

  // The design system sets `:focus { outline: none !important; }` globally.
  it.each(["Docs", "Upgrade"])("keeps the focus ring on link %s", (name) => {
    renderCampaignBanner({
      banners: [
        bannerWith({
          body: "[Docs](https://x.io/docs)",
          ctaLabel: "Upgrade",
          ctaUrl: "https://x.io/up",
        }),
      ],
    });

    const link = screen.getByRole("link", { name });

    ["outline", "outline-offset"].forEach((property) =>
      expect(link).toHaveStyleRule(
        property,
        expect.stringContaining("!important"),
        { modifier: "&&:focus-visible" },
      ),
    );
  });

  it.each([
    ["desktop", false, "40px"],
    ["mobile", true, "70px"],
  ])("fills the offset on %s", (_name, isMobile, height) => {
    mockIsMobile.mockReturnValue(isMobile);
    renderCampaignBanner({ banners: [bannerWith()] });

    expect(screen.getByTestId(BANNER_ID)).toHaveStyle({
      position: "fixed",
      top: "0px",
      boxSizing: "border-box",
      height,
    });
  });
});
