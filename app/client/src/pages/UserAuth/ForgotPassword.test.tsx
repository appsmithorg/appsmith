import "@testing-library/jest-dom/extend-expect";
import React from "react";
import { render } from "@testing-library/react";
import { Provider } from "react-redux";
import { lightTheme } from "selectors/themeSelectors";
import { ThemeProvider } from "styled-components";
import { Route, Router } from "react-router-dom";
import { createMemoryHistory } from "history";
import { createStore } from "redux";
import { reducer as formReducer } from "redux-form";
import type { FormStateMap } from "redux-form";
import { unitTestBaseMockStore } from "layoutSystems/common/dropTarget/unitTestUtils";
import ForgotPassword from "pages/UserAuth/ForgotPassword";
import { getAppsmithConfigs } from "ee/configs";
import {
  createMessage,
  FORGOT_PASSWORD_NO_EMAIL_SERVICE,
  FORGOT_PASSWORD_PAGE_SUBMIT_BUTTON_TEXT,
} from "ee/constants/messages";

jest.mock("ee/configs", () => {
  const actual = jest.requireActual("ee/configs");

  return { ...actual, getAppsmithConfigs: jest.fn(actual.getAppsmithConfigs) };
});

const actualConfigs = jest.requireActual("ee/configs").getAppsmithConfigs();

const setMailEnabled = (mailEnabled: boolean) =>
  (getAppsmithConfigs as jest.Mock).mockReturnValue({
    ...actualConfigs,
    mailEnabled,
  });

const storeState = {
  ...unitTestBaseMockStore,
  organization: {
    organizationConfiguration: {},
  },
  ui: {
    ...unitTestBaseMockStore.ui,
    users: {
      loadingStates: {},
      list: [],
      users: [],
      error: "",
      currentUser: { name: "mockUser", email: "mockUser@example.com" },
      featureFlag: { data: {}, isFetched: true, overriddenFlags: {} },
      productAlert: { config: {} },
    },
  },
};

type TestState = typeof storeState & { form?: FormStateMap };

const renderForgotPassword = () => {
  const store = createStore((state: TestState = storeState, action) => ({
    ...state,
    form: formReducer(state.form ?? {}, action),
  }));
  const history = createMemoryHistory({
    initialEntries: ["/user/forgotPassword"],
  });

  return render(
    <Provider store={store}>
      <ThemeProvider theme={lightTheme}>
        <Router history={history}>
          <Route component={ForgotPassword} />
        </Router>
      </ThemeProvider>
    </Provider>,
  );
};

describe("Forgot password page", () => {
  it("should_showHowToGetALinkAndNoForm_when_theInstanceHasNoEmailService", () => {
    // Given
    setMailEnabled(false);

    // When
    const { getByText, queryByRole } = renderForgotPassword();

    // Then
    expect(
      getByText(createMessage(FORGOT_PASSWORD_NO_EMAIL_SERVICE)),
    ).toBeInTheDocument();
    expect(queryByRole("textbox")).not.toBeInTheDocument();
    expect(
      queryByRole("button", {
        name: createMessage(FORGOT_PASSWORD_PAGE_SUBMIT_BUTTON_TEXT),
      }),
    ).not.toBeInTheDocument();
  });

  it("should_showTheFormAndNoWarning_when_theInstanceHasAnEmailService", () => {
    // Given
    setMailEnabled(true);

    // When
    const { getByRole, queryByText } = renderForgotPassword();

    // Then
    expect(getByRole("textbox")).toBeInTheDocument();
    expect(
      getByRole("button", {
        name: createMessage(FORGOT_PASSWORD_PAGE_SUBMIT_BUTTON_TEXT),
      }),
    ).toBeInTheDocument();
    expect(
      queryByText(createMessage(FORGOT_PASSWORD_NO_EMAIL_SERVICE)),
    ).not.toBeInTheDocument();
  });
});
