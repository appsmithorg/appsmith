import "@testing-library/jest-dom/extend-expect";
import React from "react";
import { act, render } from "@testing-library/react";
import { Provider } from "react-redux";
import { lightTheme } from "selectors/themeSelectors";
import { ThemeProvider } from "styled-components";
import { Router } from "react-router-dom";
import { createMemoryHistory } from "history";
import { createStore } from "redux";
import { reducer as formReducer, setSubmitSucceeded } from "redux-form";
import type { FormStateMap } from "redux-form";
import { unitTestBaseMockStore } from "layoutSystems/common/dropTarget/unitTestUtils";
import { getAppsmithConfigs } from "ee/configs";
import { INVITE_USERS_TO_WORKSPACE_FORM } from "ee/constants/forms";
import InviteUsersForm from "./InviteUsersForm";
import { INVITE_WITHOUT_EMAIL_NOTE_TEST_ID } from "ee/pages/workspace/InviteWithoutEmailNote";

jest.mock("ee/configs", () => {
  const actual = jest.requireActual("ee/configs");

  return { ...actual, getAppsmithConfigs: jest.fn(actual.getAppsmithConfigs) };
});

const actualConfigs = jest.requireActual("ee/configs").getAppsmithConfigs();

const storeState = {
  ...unitTestBaseMockStore,
  ui: {
    ...unitTestBaseMockStore.ui,
    workspaces: {
      ...unitTestBaseMockStore.ui.workspaces,
      workspaceRoles: [],
      groupSuggestions: [],
    },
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

const renderForm = () => {
  const store = createStore((state: TestState = storeState, action) => ({
    ...state,
    form: formReducer(state.form ?? {}, action),
  }));
  const history = createMemoryHistory();
  const view = render(
    <Provider store={store}>
      <ThemeProvider theme={lightTheme}>
        <Router history={history}>
          <InviteUsersForm workspaceId="workspace-id" />
        </Router>
      </ThemeProvider>
    </Provider>,
  );

  return { store, ...view };
};

describe("Invite users form", () => {
  it("should_showTheNoteAboutNoEmail_when_anInviteSucceedsAndEmailIsOff", () => {
    // Given
    (getAppsmithConfigs as jest.Mock).mockReturnValue({
      ...actualConfigs,
      cloudHosting: false,
      mailEnabled: false,
    });
    const { getByTestId, queryByTestId, store } = renderForm();

    expect(
      queryByTestId(INVITE_WITHOUT_EMAIL_NOTE_TEST_ID),
    ).not.toBeInTheDocument();

    // When
    act(() => {
      store.dispatch(setSubmitSucceeded(INVITE_USERS_TO_WORKSPACE_FORM));
    });

    // Then
    expect(getByTestId(INVITE_WITHOUT_EMAIL_NOTE_TEST_ID)).toBeInTheDocument();
  });
});
