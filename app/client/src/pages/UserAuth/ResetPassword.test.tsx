import "@testing-library/jest-dom/extend-expect";
import React from "react";
import { fireEvent, render } from "@testing-library/react";
import { Provider } from "react-redux";
import { lightTheme } from "selectors/themeSelectors";
import { ThemeProvider } from "styled-components";
import { Route, Router } from "react-router-dom";
import { createMemoryHistory } from "history";
import { applyMiddleware, createStore } from "redux";
import type { Middleware } from "redux";
import { reducer as formReducer } from "redux-form";
import type { FormStateMap } from "redux-form";
import { unitTestBaseMockStore } from "layoutSystems/common/dropTarget/unitTestUtils";
import ResetPassword from "pages/UserAuth/ResetPassword";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import {
  createMessage,
  RESET_PASSWORD_RESET_SUCCESS,
  RESET_PASSWORD_SUBMIT_BUTTON_TEXT,
} from "ee/constants/messages";

const NEW_PASSWORD = "New-Password-1234";

const storeState = {
  ...unitTestBaseMockStore,
  organization: {
    organizationConfiguration: {},
  },
  ui: {
    ...unitTestBaseMockStore.ui,
    auth: { isTokenValid: true, isValidatingToken: false },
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

// Stands in for the saga: the server accepted the new password.
const acceptReset: Middleware = () => (next) => (action) => {
  if (action.type === ReduxActionTypes.RESET_USER_PASSWORD_INIT) {
    action.payload.resolve();
  }

  return next(action);
};

const renderResetPassword = () => {
  const store = createStore(
    (state: TestState = storeState, action) => ({
      ...state,
      form: formReducer(state.form ?? {}, action),
    }),
    applyMiddleware(acceptReset),
  );
  const history = createMemoryHistory({
    initialEntries: ["/user/resetPassword?token=a-token"],
  });

  return render(
    <Provider store={store}>
      <ThemeProvider theme={lightTheme}>
        <Router history={history}>
          <Route component={ResetPassword} />
        </Router>
      </ThemeProvider>
    </Provider>,
  );
};

describe("Reset password page", () => {
  it("should_removeThePasswordFieldAndTheButton_when_thePasswordWasReset", async () => {
    // Given
    const { container, findByText, getByRole, queryByRole } =
      renderResetPassword();
    const passwordField = container.querySelector('input[type="password"]');

    expect(passwordField).toBeInTheDocument();
    fireEvent.change(passwordField as Element, {
      target: { value: NEW_PASSWORD },
    });

    // When
    fireEvent.click(
      getByRole("button", {
        name: createMessage(RESET_PASSWORD_SUBMIT_BUTTON_TEXT),
      }),
    );

    // Then
    await findByText(createMessage(RESET_PASSWORD_RESET_SUCCESS));
    expect(
      container.querySelector('input[type="password"]'),
    ).not.toBeInTheDocument();
    expect(
      queryByRole("button", {
        name: createMessage(RESET_PASSWORD_SUBMIT_BUTTON_TEXT),
      }),
    ).not.toBeInTheDocument();
  });
});
