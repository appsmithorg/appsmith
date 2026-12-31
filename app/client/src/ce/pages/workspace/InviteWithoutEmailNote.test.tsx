import "@testing-library/jest-dom/extend-expect";
import React from "react";
import { render } from "@testing-library/react";
import { Provider } from "react-redux";
import { lightTheme } from "selectors/themeSelectors";
import { ThemeProvider } from "styled-components";
import { Router } from "react-router-dom";
import { createMemoryHistory } from "history";
import { createStore } from "redux";
import { unitTestBaseMockStore } from "layoutSystems/common/dropTarget/unitTestUtils";
import { getAppsmithConfigs } from "ee/configs";
import {
  createMessage,
  INVITE_USERS_NO_EMAIL_ASK_ADMIN,
  INVITE_USERS_NO_EMAIL_GENERATE_LINK,
  INVITE_USERS_NO_EMAIL_OPEN_ACCOUNT_RECOVERY,
} from "ee/constants/messages";
import InviteWithoutEmailNote, {
  INVITE_WITHOUT_EMAIL_NOTE_TEST_ID,
} from "ee/pages/workspace/InviteWithoutEmailNote";

jest.mock("ee/configs", () => {
  const actual = jest.requireActual("ee/configs");

  return { ...actual, getAppsmithConfigs: jest.fn(actual.getAppsmithConfigs) };
});

const actualConfigs = jest.requireActual("ee/configs").getAppsmithConfigs();

const setConfigs = (configs: { mailEnabled: boolean; cloudHosting: boolean }) =>
  (getAppsmithConfigs as jest.Mock).mockReturnValue({
    ...actualConfigs,
    ...configs,
  });

const renderNote = ({
  isMultiOrg = false,
  isSuperUser,
}: {
  isMultiOrg?: boolean;
  isSuperUser: boolean;
}) => {
  const storeState = {
    ...unitTestBaseMockStore,
    ui: {
      ...unitTestBaseMockStore.ui,
      users: {
        loadingStates: {},
        list: [],
        users: [],
        error: "",
        currentUser: {
          name: "mockUser",
          email: "mockUser@example.com",
          isSuperUser,
        },
        featureFlag: {
          data: { license_multi_org_enabled: isMultiOrg },
          isFetched: true,
          overriddenFlags: {},
        },
        productAlert: { config: {} },
      },
    },
  };
  const store = createStore((state = storeState) => state);
  const history = createMemoryHistory();

  return render(
    <Provider store={store}>
      <ThemeProvider theme={lightTheme}>
        <Router history={history}>
          <InviteWithoutEmailNote />
        </Router>
      </ThemeProvider>
    </Provider>,
  );
};

describe("Note after an invite on an instance with no email service", () => {
  it("should_showTheNoteWithALinkToAccountRecovery_when_emailIsOffAndTheUserMayGenerateLinks", () => {
    // Given
    setConfigs({ mailEnabled: false, cloudHosting: false });

    // When
    const { getByRole, getByText } = renderNote({ isSuperUser: true });

    // Then
    expect(
      getByText(createMessage(INVITE_USERS_NO_EMAIL_GENERATE_LINK)),
    ).toBeInTheDocument();
    expect(
      getByRole("link", {
        name: createMessage(INVITE_USERS_NO_EMAIL_OPEN_ACCOUNT_RECOVERY),
      }),
    ).toHaveAttribute("href", "/settings/account-recovery");
  });

  it("should_showTheNoteWithNoLink_when_emailIsOffAndTheUserMayNotGenerateLinks", () => {
    // Given
    setConfigs({ mailEnabled: false, cloudHosting: false });

    // When
    const { getByText, queryByRole } = renderNote({ isSuperUser: false });

    // Then
    expect(
      getByText(createMessage(INVITE_USERS_NO_EMAIL_ASK_ADMIN)),
    ).toBeInTheDocument();
    expect(queryByRole("link")).not.toBeInTheDocument();
  });

  it("should_showNothing_when_theInstanceHasAnEmailService", () => {
    // Given
    setConfigs({ mailEnabled: true, cloudHosting: false });

    // When
    const { queryByTestId } = renderNote({ isSuperUser: true });

    // Then
    expect(
      queryByTestId(INVITE_WITHOUT_EMAIL_NOTE_TEST_ID),
    ).not.toBeInTheDocument();
  });

  it("should_showNothing_when_theInstanceIsAppsmithCloud", () => {
    // Given
    setConfigs({ mailEnabled: false, cloudHosting: true });

    // When
    const { queryByTestId } = renderNote({ isSuperUser: true });

    // Then
    expect(
      queryByTestId(INVITE_WITHOUT_EMAIL_NOTE_TEST_ID),
    ).not.toBeInTheDocument();
  });

  it("should_showNothing_when_theInstanceHasSeveralOrganizations", () => {
    // Given
    // Such an instance has no Account recovery, so the note has no advice.
    setConfigs({ mailEnabled: false, cloudHosting: false });

    // When
    const { queryByTestId } = renderNote({
      isMultiOrg: true,
      isSuperUser: true,
    });

    // Then
    expect(
      queryByTestId(INVITE_WITHOUT_EMAIL_NOTE_TEST_ID),
    ).not.toBeInTheDocument();
  });
});
