import "@testing-library/jest-dom";
import React from "react";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { Provider } from "react-redux";
import configureStore from "redux-mock-store";
import { ThemeProvider } from "styled-components";
import { theme } from "constants/DefaultTheme";
import { getAppsmithConfigs } from "ee/configs";
import { ACCOUNT_RECOVERY, createMessage } from "ee/constants/messages";
import type { AdminConfigType } from "ee/pages/AdminSettings/config/types";
import {
  ACCOUNT_RECOVERY_OPEN_TEST_ID,
  ACCOUNT_RECOVERY_PAGE_TEST_ID,
  AccountRecoveryPage,
} from "./AccountRecoveryPage";
import { ACCOUNT_RECOVERY_TEST_IDS as IDS } from "./GenerateRecoveryLinkModal";

jest.mock("ee/configs", () => ({
  ...jest.requireActual("ee/configs"),
  getAppsmithConfigs: jest.fn(),
}));

jest.mock("ee/api/AccountRecoveryApi", () => ({
  __esModule: true,
  default: { generateLink: jest.fn() },
}));

const getConfigs = getAppsmithConfigs as jest.Mock;
const actualConfigs = jest.requireActual("ee/configs").getAppsmithConfigs();
const CATEGORY = {} as AdminConfigType;

interface StoreOptions {
  isSuperUser?: boolean;
  multiOrg?: boolean;
}

function renderPage({
  isSuperUser = true,
  multiOrg = false,
}: StoreOptions = {}) {
  const store = configureStore()({
    ui: {
      users: {
        currentUser: {
          email: "admin@example.com",
          isSuperUser,
          adminSettingsVisible: true,
        },
        featureFlag: {
          data: { license_multi_org_enabled: multiOrg },
          overriddenFlags: {},
        },
      },
    },
  });

  return render(
    <Provider store={store}>
      <ThemeProvider theme={theme}>
        <AccountRecoveryPage category={CATEGORY} />
      </ThemeProvider>
    </Provider>,
  );
}

describe("AccountRecoveryPage", () => {
  beforeEach(() => {
    getConfigs.mockReturnValue({ ...actualConfigs, cloudHosting: false });
  });

  it("should_explainThePageAndOfferGenerateLink_when_instanceAdministrator", () => {
    renderPage();

    expect(
      screen.getByRole("heading", {
        level: 1,
        name: createMessage(ACCOUNT_RECOVERY.title),
      }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(createMessage(ACCOUNT_RECOVERY.subText)),
    ).toBeInTheDocument();
    expect(
      screen.getByText(createMessage(ACCOUNT_RECOVERY.passwordNote)),
    ).toBeInTheDocument();
    expect(screen.getByTestId(ACCOUNT_RECOVERY_OPEN_TEST_ID)).toHaveTextContent(
      createMessage(ACCOUNT_RECOVERY.openModal),
    );
    expect(screen.queryByTestId(IDS.modal)).not.toBeInTheDocument();
  });

  it("should_openTheModalWithAnEmptyEditableEmail_when_generateLinkClicked", () => {
    renderPage();

    fireEvent.click(screen.getByTestId(ACCOUNT_RECOVERY_OPEN_TEST_ID));

    expect(screen.getByTestId(IDS.modal)).toBeInTheDocument();
    expect(screen.getByTestId(IDS.email)).toHaveValue("");
    expect(screen.getByTestId(IDS.email)).not.toHaveAttribute("readonly");
  });

  it("should_closeTheModal_when_cancelClicked", () => {
    renderPage();

    fireEvent.click(screen.getByTestId(ACCOUNT_RECOVERY_OPEN_TEST_ID));
    fireEvent.click(screen.getByTestId(IDS.cancel));

    expect(screen.queryByTestId(IDS.modal)).not.toBeInTheDocument();
  });

  it("should_returnFocusToTheGenerateLinkButton_when_theModalCloses", async () => {
    renderPage();

    const opener = screen.getByTestId(ACCOUNT_RECOVERY_OPEN_TEST_ID);

    opener.focus();
    fireEvent.click(opener);
    expect(opener).not.toHaveFocus();

    fireEvent.click(screen.getByTestId(IDS.cancel));

    await waitFor(() => expect(opener).toHaveFocus());
  });

  it("should_renderNothing_when_notInstanceAdministrator", () => {
    renderPage({ isSuperUser: false });

    expect(
      screen.queryByTestId(ACCOUNT_RECOVERY_PAGE_TEST_ID),
    ).not.toBeInTheDocument();
  });

  it("should_renderNothing_when_multiOrg", () => {
    renderPage({ multiOrg: true });

    expect(
      screen.queryByTestId(ACCOUNT_RECOVERY_PAGE_TEST_ID),
    ).not.toBeInTheDocument();
  });

  it("should_renderNothing_when_appsmithCloud", () => {
    getConfigs.mockReturnValue({ ...actualConfigs, cloudHosting: true });

    renderPage();

    expect(
      screen.queryByTestId(ACCOUNT_RECOVERY_PAGE_TEST_ID),
    ).not.toBeInTheDocument();
  });
});
