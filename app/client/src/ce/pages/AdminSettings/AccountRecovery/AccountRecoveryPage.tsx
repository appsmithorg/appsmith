import React, { useCallback, useState } from "react";
import { useSelector } from "react-redux";
import styled from "styled-components";
import { Button, Text } from "@appsmith/ads";
import { ACCOUNT_RECOVERY, createMessage } from "ee/constants/messages";
import type { AdminConfigType } from "ee/pages/AdminSettings/config/types";
import { selectFeatureFlags } from "ee/selectors/featureFlagsSelectors";
import {
  HeaderWrapper,
  SettingsFormWrapper,
  SettingsHeader,
  SettingsSubHeader,
  Wrapper,
} from "pages/AdminSettings/components";
import { getCurrentUser } from "selectors/usersSelectors";
import { isAccountRecoveryAvailable } from "./availability";
import { GenerateRecoveryLinkModal } from "./GenerateRecoveryLinkModal";

export const ACCOUNT_RECOVERY_PAGE_TEST_ID = "t--account-recovery-page";
export const ACCOUNT_RECOVERY_OPEN_TEST_ID = "t--account-recovery-open";

export interface AccountRecoveryPageProps {
  category: AdminConfigType;
}

const Body = styled.div`
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--ads-v2-spaces-4);
`;

function PageContent() {
  const [isModalOpen, setIsModalOpen] = useState(false);
  const openModal = useCallback(() => setIsModalOpen(true), []);
  const closeModal = useCallback(() => setIsModalOpen(false), []);

  return (
    <Wrapper data-testid={ACCOUNT_RECOVERY_PAGE_TEST_ID}>
      <SettingsFormWrapper>
        <HeaderWrapper>
          <SettingsHeader
            color="var(--ads-v2-color-fg-emphasis-plus)"
            kind="heading-l"
            renderAs="h1"
          >
            {createMessage(ACCOUNT_RECOVERY.title)}
          </SettingsHeader>
          <SettingsSubHeader kind="body-m" renderAs="p">
            {createMessage(ACCOUNT_RECOVERY.subText)}
          </SettingsSubHeader>
        </HeaderWrapper>
        <Body>
          <Text kind="body-m" renderAs="p">
            {createMessage(ACCOUNT_RECOVERY.passwordNote)}
          </Text>
          <Button
            data-testid={ACCOUNT_RECOVERY_OPEN_TEST_ID}
            kind="primary"
            onClick={openModal}
            size="md"
          >
            {createMessage(ACCOUNT_RECOVERY.openModal)}
          </Button>
        </Body>
      </SettingsFormWrapper>
      <GenerateRecoveryLinkModal isOpen={isModalOpen} onClose={closeModal} />
    </Wrapper>
  );
}

/**
 * Admin Settings → Account recovery. Renders nothing unless the user is an
 * instance administrator on a self-hosted instance with one organization. The
 * server enforces the same rule. The admin settings router passes `category`;
 * the page does not read it.
 */
export function AccountRecoveryPage(
  // eslint-disable-next-line @typescript-eslint/no-unused-vars
  props: AccountRecoveryPageProps,
): JSX.Element | null {
  const user = useSelector(getCurrentUser);
  const featureFlags = useSelector(selectFeatureFlags);

  if (!isAccountRecoveryAvailable(user, featureFlags)) return null;

  return <PageContent />;
}

export default AccountRecoveryPage;
