import React, { useEffect } from "react";
import { useDispatch, useSelector } from "react-redux";
import styled, { css } from "styled-components";
import { Banner, type CalloutKind } from "@appsmith/ads";
import {
  dismissCampaignBanner,
  fetchCampaignBanners,
} from "actions/campaignBannerActions";
import { ANONYMOUS_USERNAME } from "constants/userConstants";
import {
  DESKTOP_BANNER_OFFSET,
  MOBILE_BANNER_OFFSET,
} from "pages/common/bannerOffsets";
import {
  useIsHomePage,
  useVisibleCampaignBanner,
} from "pages/common/useVisibleCampaignBanner";
import { getCurrentUser } from "selectors/usersSelectors";
import { useIsMobileDevice } from "utils/hooks/useDeviceDetect";
import type { BannerBodyNode } from "./parseBannerBody";
import { isSafeBannerUrl, parseBannerBody } from "./parseBannerBody";

// A Map, because the tone is untrusted and could name an Object.prototype key.
const TONE_TO_KIND = new Map<string, CalloutKind>([
  ["CRITICAL", "error"],
  ["WARNING", "warning"],
  ["SUCCESS", "success"],
]);

// The text can be cut with an ellipsis only if every flex ancestor may shrink
// below its content width, so the design-system containers get `min-width: 0`.
const StyledBanner = styled(Banner)<{ $isMobile: boolean }>`
  position: fixed;
  z-index: 2;
  width: 100%;
  height: ${({ $isMobile }) =>
    $isMobile ? MOBILE_BANNER_OFFSET : DESKTOP_BANNER_OFFSET}px;
  box-sizing: border-box;
  display: flex;
  align-items: center;
  justify-content: center;
  top: 0;

  .ads-v2-callout__children {
    min-width: 0;
  }

  .ads-v2-callout__children-child {
    display: flex;
    gap: var(--ads-v2-spaces-3);
    min-width: 0;
  }

  strong {
    font-weight: var(--ads-v2-font-weight-bold);
  }
`;

// The padding leaves room for the focus ring of a body link and for the CTA
// underline, which the hidden overflow would cut. The negative margin keeps the
// layout height unchanged.
const singleLine = css`
  padding: var(--ads-v2-spaces-2) 0;
  margin: calc(-1 * var(--ads-v2-spaces-2)) 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
`;

const BannerText = styled.span`
  ${singleLine}
  min-width: 0;
`;

// Matches the design-system secondary link. `&&` outranks Blueprint's `a:hover`.
// The focus ring needs `!important` to override the design system's global
// `:focus { outline: none !important; }`.
const BannerLink = styled.a`
  && {
    color: inherit;
    text-decoration: underline;
    text-decoration-color: var(
      --ads-v2-colors-action-secondary-surface-default-border
    );
  }

  &&:hover {
    text-decoration-color: var(--ads-v2-color-border-emphasis);
  }

  &&:focus-visible {
    outline: var(--ads-v2-border-width-outline) solid
      var(--ads-v2-color-outline) !important;
    outline-offset: var(--ads-v2-offset-outline) !important;
    border-radius: var(--ads-v2-border-radius);
  }
`;

// The width limit keeps a long label clear of the close button and leaves room
// for the text.
const BannerCta = styled(BannerLink)`
  ${singleLine}
  flex-shrink: 0;
  max-width: 40vw;
  text-underline-offset: var(--ads-v2-spaces-2);
`;

const renderBodyNode = (node: BannerBodyNode, index: number) => {
  switch (node.type) {
    case "bold":
      return <strong key={index}>{node.text}</strong>;
    case "link":
      return (
        <BannerLink
          href={node.url}
          key={index}
          rel="noopener noreferrer"
          target="_blank"
        >
          {node.text}
        </BannerLink>
      );
    default:
      return <React.Fragment key={index}>{node.text}</React.Fragment>;
  }
};

/**
 * The Banner Studio banner, shown as the top bar of the home page. It also
 * fetches the banners on each arrival there. All banner text is untrusted, so
 * it is rendered only as React elements.
 */
export default function CampaignBanner(): JSX.Element | null {
  const dispatch = useDispatch();
  const banner = useVisibleCampaignBanner();
  const email = useSelector(getCurrentUser)?.email;
  const isHomePage = useIsHomePage();
  const isMobile = useIsMobileDevice();

  useEffect(
    function fetchBannersOnHomePage() {
      if (isHomePage && email && email !== ANONYMOUS_USERNAME) {
        dispatch(fetchCampaignBanners());
      }
    },
    [dispatch, isHomePage, email],
  );

  if (!banner) return null;

  const { body, ctaLabel, ctaUrl, dismissMode, key, title, tone } = banner;
  const bodyNodes = parseBannerBody(body);
  const bodyText = bodyNodes.map((node) => node.text).join("");
  const plainText = [title, bodyText].filter(Boolean).join(" ");

  return (
    <StyledBanner
      $isMobile={isMobile}
      data-testid="t--campaign-banner"
      isClosable={dismissMode !== "NONE"}
      // The design-system banner keeps its own closed state, so each campaign
      // banner needs its own instance.
      key={key}
      kind={TONE_TO_KIND.get(tone ?? "") ?? "info"}
      onClose={() => dispatch(dismissCampaignBanner({ key, dismissMode }))}
    >
      <BannerText title={plainText}>
        <strong>{title}</strong>
        {bodyNodes.length > 0 && " "}
        {bodyNodes.map(renderBodyNode)}
      </BannerText>
      {ctaUrl && isSafeBannerUrl(ctaUrl) && ctaLabel?.trim() && (
        <BannerCta
          href={ctaUrl}
          rel="noopener noreferrer"
          target="_blank"
          title={ctaLabel}
        >
          {ctaLabel}
        </BannerCta>
      )}
    </StyledBanner>
  );
}
