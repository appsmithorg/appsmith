import "@testing-library/jest-dom";
import React from "react";
import { act, fireEvent, render, screen } from "@testing-library/react";
import { Provider } from "react-redux";
import configureStore from "redux-mock-store";
import { ThemeProvider } from "styled-components";
import copy from "copy-to-clipboard";
import { toast } from "@appsmith/ads";
import { theme } from "constants/DefaultTheme";
import AccountRecoveryApi from "ee/api/AccountRecoveryApi";
import type {
  AccountRecoveryErrorKind,
  AccountRecoveryLinkResult,
  AccountRecoveryLinkType,
} from "ee/api/AccountRecoveryApi";
import { ACCOUNT_RECOVERY, createMessage } from "ee/constants/messages";
import AnalyticsUtil from "ee/utils/AnalyticsUtil";
import {
  ACCOUNT_RECOVERY_TEST_IDS as IDS,
  GenerateRecoveryLinkModal,
} from "./GenerateRecoveryLinkModal";

jest.mock("ee/api/AccountRecoveryApi", () => ({
  __esModule: true,
  default: { generateLink: jest.fn() },
}));

jest.mock("copy-to-clipboard", () => ({
  __esModule: true,
  default: jest.fn(),
}));

const generateLink = AccountRecoveryApi.generateLink as jest.Mock;
const copyMock = copy as jest.Mock;

const ADMIN_EMAIL = "admin@example.com";
const TARGET_EMAIL = "person@example.com";
const ADMIN_PASSWORD = "admin-Passw0rd!";
const LINK =
  "https://appsmith.example.com/user/resetPassword?token=one-time-secret";
const NOW = new Date("2026-03-04T12:00:00.000Z").getTime();
const FIFTEEN_MINUTES_MS = 15 * 60 * 1000;
const SERVER_COMMAND = createMessage(ACCOUNT_RECOVERY.serverCommand);

function success(
  type: AccountRecoveryLinkType = "RECOVERY",
  expiresAt = new Date(NOW + FIFTEEN_MINUTES_MS).toISOString(),
): AccountRecoveryLinkResult {
  return { ok: true, data: { link: LINK, expiresAt, type } };
}

function failure(error: AccountRecoveryErrorKind): AccountRecoveryLinkResult {
  return { ok: false, error };
}

function makeStore() {
  return configureStore()({
    ui: { users: { currentUser: { email: ADMIN_EMAIL, isSuperUser: true } } },
  });
}

interface HarnessProps {
  email?: string;
  onClose?: () => void;
  isOpen?: boolean;
}

function Harness({ email, isOpen = true, onClose = jest.fn() }: HarnessProps) {
  return (
    <ThemeProvider theme={theme}>
      <GenerateRecoveryLinkModal
        email={email}
        isOpen={isOpen}
        onClose={onClose}
      />
    </ThemeProvider>
  );
}

function renderModal(props: HarnessProps = {}) {
  const store = makeStore();
  const view = render(
    <Provider store={store}>
      <Harness {...props} />
    </Provider>,
  );
  const rerender = (next: HarnessProps) =>
    view.rerender(
      <Provider store={store}>
        <Harness {...next} />
      </Provider>,
    );

  return { store, rerender };
}

const emailInput = () => screen.getByTestId(IDS.email) as HTMLInputElement;
const passwordInput = () =>
  screen.getByTestId(IDS.password) as HTMLInputElement;
const submitButton = () => screen.getByTestId(IDS.submit);
const alertRegionOf = (element: HTMLElement) =>
  element.closest('[role="alert"]');

/** A promise the test settles by hand, to hold a request open. */
function pendingResponse() {
  let resolve: (value: AccountRecoveryLinkResult) => void = () => {};
  const promise = new Promise<AccountRecoveryLinkResult>((r) => {
    resolve = r;
  });

  return { promise, resolve };
}

function expireTheLink() {
  act(() => {
    jest.advanceTimersByTime(FIFTEEN_MINUTES_MS);
  });
}

/**
 * Presses the pointer outside the dialog. Radix starts to listen for this one
 * timer tick after the dialog opens.
 */
function pressOutsideTheDialog() {
  act(() => {
    jest.advanceTimersByTime(10);
  });
  fireEvent.pointerDown(document.body);
}

/** The text of the elements that `aria-describedby` points to, in order. */
function describedBy(element: HTMLElement): string {
  return (element.getAttribute("aria-describedby") ?? "")
    .split(" ")
    .filter(Boolean)
    .map((id) => document.getElementById(id)?.textContent ?? `(no #${id})`)
    .join(" ");
}

function fillForm(email: string | null = TARGET_EMAIL) {
  if (email !== null) {
    fireEvent.change(emailInput(), { target: { value: email } });
  }

  fireEvent.change(passwordInput(), { target: { value: ADMIN_PASSWORD } });
}

async function submitForm() {
  await act(async () => {
    fireEvent.click(submitButton());
  });
}

async function generate(
  result: AccountRecoveryLinkResult,
  email: string | null = TARGET_EMAIL,
) {
  generateLink.mockResolvedValue(result);
  fillForm(email);
  await submitForm();
}

describe("GenerateRecoveryLinkModal", () => {
  let logEvent: jest.SpyInstance;
  let toastShow: jest.SpyInstance;

  beforeEach(() => {
    jest.useFakeTimers();
    jest.setSystemTime(NOW);
    jest.clearAllMocks();
    copyMock.mockReturnValue(true);
    logEvent = jest.spyOn(AnalyticsUtil, "logEvent").mockImplementation();
    toastShow = jest.spyOn(toast, "show").mockImplementation();
  });

  afterEach(() => {
    jest.useRealTimers();
    jest.restoreAllMocks();
  });

  describe("form", () => {
    it("should_renderAnEmptyLabelledForm_when_openedWithoutEmail", () => {
      renderModal();

      expect(
        screen.getByLabelText(createMessage(ACCOUNT_RECOVERY.emailLabel), {
          exact: false,
        }),
      ).toBe(emailInput());
      expect(
        screen.getByLabelText(createMessage(ACCOUNT_RECOVERY.passwordLabel), {
          exact: false,
        }),
      ).toBe(passwordInput());
      expect(emailInput()).toHaveValue("");
      expect(emailInput()).not.toHaveAttribute("readonly");
      expect(passwordInput()).toHaveValue("");
      expect(passwordInput()).toHaveAttribute("type", "password");
      expect(passwordInput()).toHaveAttribute(
        "autocomplete",
        "current-password",
      );
      expect(
        screen.getByText(createMessage(ACCOUNT_RECOVERY.explanation)),
      ).toBeInTheDocument();
      expect(describedBy(passwordInput())).toBe(
        createMessage(ACCOUNT_RECOVERY.passwordHelp),
      );
      expect(passwordInput()).not.toHaveAttribute("aria-invalid");
    });

    it("should_nameTheDialogWithTheModalTitle_when_opened", () => {
      renderModal();

      const title = createMessage(ACCOUNT_RECOVERY.modalTitle);
      const dialog = screen.getByRole("dialog", { name: title });

      expect(dialog).toBe(screen.getByTestId(IDS.modal));
      expect(screen.getByRole("heading", { name: title })).toBeInTheDocument();

      // Every element that names the dialog must exist.
      const labelledBy = dialog.getAttribute("aria-labelledby");

      if (labelledBy !== null) {
        expect(document.getElementById(labelledBy)).not.toBeNull();
      }
    });

    it("should_focusTheEmail_when_openedWithoutEmail", () => {
      renderModal();

      expect(emailInput()).toHaveFocus();
    });

    it("should_lockTheEmailAndFocusThePassword_when_openedWithEmail", () => {
      renderModal({ email: TARGET_EMAIL });

      expect(emailInput()).toHaveValue(TARGET_EMAIL);
      expect(emailInput()).toHaveAttribute("readonly");
      expect(passwordInput()).toHaveValue("");
      expect(passwordInput()).toHaveFocus();
    });

    it("should_disableGenerate_until_bothFieldsHaveText", () => {
      renderModal();

      expect(submitButton()).toBeDisabled();

      fireEvent.change(emailInput(), { target: { value: TARGET_EMAIL } });
      expect(submitButton()).toBeDisabled();

      fireEvent.change(emailInput(), { target: { value: "   " } });
      fireEvent.change(passwordInput(), { target: { value: ADMIN_PASSWORD } });
      expect(submitButton()).toBeDisabled();

      fireEvent.change(emailInput(), { target: { value: TARGET_EMAIL } });
      expect(submitButton()).toBeEnabled();
    });

    it("should_sendTheTrimmedEmailAndThePassword_when_submitted", async () => {
      renderModal();

      await generate(success(), `  ${TARGET_EMAIL} `);

      expect(generateLink).toHaveBeenCalledTimes(1);
      expect(generateLink).toHaveBeenCalledWith({
        email: TARGET_EMAIL,
        currentPassword: ADMIN_PASSWORD,
      });
    });

    it("should_callTheApiOnce_when_submittedTwiceBeforeTheResponse", async () => {
      const request = pendingResponse();

      generateLink.mockReturnValue(request.promise);
      renderModal();
      fillForm();

      const form = submitButton().closest("form") as HTMLFormElement;

      // Both submits arrive before React renders the disabled button.
      await act(async () => {
        fireEvent.submit(form);
        fireEvent.submit(form);
      });

      expect(generateLink).toHaveBeenCalledTimes(1);
      expect(submitButton()).toBeDisabled();

      await act(async () => {
        fireEvent.submit(form);
      });

      expect(generateLink).toHaveBeenCalledTimes(1);

      await act(async () => {
        request.resolve(success());
      });

      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
    });

    it("should_pairThePasswordWithTheAdministrator_forPasswordManagers", () => {
      renderModal({ email: TARGET_EMAIL });

      const username = screen.getByTestId(IDS.adminUsername);

      expect(username).toHaveValue(ADMIN_EMAIL);
      expect(username).toHaveAttribute("autocomplete", "username");
      expect(username).toHaveAttribute("readonly");
      expect(username).toHaveAttribute("aria-hidden", "true");
      expect(username).toHaveAttribute("tabindex", "-1");
      // It comes after the account email and just before the password.
      expect(
        emailInput().compareDocumentPosition(username) &
          Node.DOCUMENT_POSITION_FOLLOWING,
      ).toBeTruthy();
      expect(
        username.compareDocumentPosition(passwordInput()) &
          Node.DOCUMENT_POSITION_FOLLOWING,
      ).toBeTruthy();
      expect(emailInput()).toHaveAttribute("autocomplete", "off");
      expect(passwordInput()).toHaveAttribute(
        "autocomplete",
        "current-password",
      );
    });

    it("should_warn_when_theEmailIsTheAdministratorsOwn", () => {
      renderModal();

      expect(screen.queryByTestId(IDS.selfWarning)).not.toBeInTheDocument();

      fireEvent.change(emailInput(), {
        target: { value: ` ${ADMIN_EMAIL.toUpperCase()} ` },
      });

      expect(screen.getByTestId(IDS.selfWarning)).toHaveTextContent(
        createMessage(ACCOUNT_RECOVERY.selfWarning),
      );
      // The warning does not block the request.
      fireEvent.change(passwordInput(), { target: { value: ADMIN_PASSWORD } });
      expect(submitButton()).toBeEnabled();
    });
  });

  describe("result", () => {
    it.each([
      [
        "RECOVERY",
        createMessage(ACCOUNT_RECOVERY.resultRecovery, TARGET_EMAIL),
      ],
      [
        "ACTIVATION",
        createMessage(ACCOUNT_RECOVERY.resultActivation, TARGET_EMAIL),
      ],
    ] as const)(
      "should_describeThe%sLink_when_serverReturnsIt",
      async (type, wording) => {
        renderModal();

        await generate(success(type));

        const result = screen.getByTestId(IDS.result);

        expect(result).toHaveTextContent(wording);
        expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
        expect(screen.getByTestId(IDS.link)).toHaveAttribute("readonly");
        expect(screen.queryByTestId(IDS.password)).not.toBeInTheDocument();
      },
    );

    it.each([
      ["RECOVERY", createMessage(ACCOUNT_RECOVERY.recoveryLinkLabel)],
      ["ACTIVATION", createMessage(ACCOUNT_RECOVERY.activationLinkLabel)],
    ] as const)("should_labelThe%sLinkFieldByItsType", async (type, label) => {
      renderModal();

      await generate(success(type));

      expect(screen.getByLabelText(label)).toBe(screen.getByTestId(IDS.link));
    });

    it("should_showTheShareNoteAboveTheLink_when_linkArrives", async () => {
      renderModal();

      await generate(success());

      const note = screen.getByTestId(IDS.shareNote);

      expect(note).toHaveTextContent(createMessage(ACCOUNT_RECOVERY.shareNote));
      expect(
        note.compareDocumentPosition(screen.getByTestId(IDS.link)) &
          Node.DOCUMENT_POSITION_FOLLOWING,
      ).toBeTruthy();
    });

    it("should_showTheExpiryTimeAndCountdown_when_linkArrives", async () => {
      renderModal();

      await generate(success());

      expect(screen.getByTestId(IDS.expiry)).toHaveTextContent(
        createMessage(
          ACCOUNT_RECOVERY.expiresAt,
          new Date(NOW + FIFTEEN_MINUTES_MS).toLocaleTimeString([], {
            hour: "numeric",
            minute: "2-digit",
          }),
        ),
      );
      // Hour and minute only: the seconds of the expiry time are not shown.
      expect(screen.getByTestId(IDS.expiry).textContent).not.toMatch(
        /\d:\d\d:\d\d/,
      );
      expect(screen.getByTestId(IDS.countdown)).toHaveTextContent(
        createMessage(ACCOUNT_RECOVERY.timeLeft, "15:00"),
      );

      act(() => {
        jest.advanceTimersByTime(61 * 1000);
      });

      expect(screen.getByTestId(IDS.countdown)).toHaveTextContent(
        createMessage(ACCOUNT_RECOVERY.timeLeft, "13:59"),
      );
    });

    it("should_moveFocusToTheResult_when_linkArrives", async () => {
      renderModal();

      await generate(success());

      expect(screen.getByTestId(IDS.result)).toHaveFocus();
    });

    it("should_copyTheLinkAndConfirm_when_copyClicked", async () => {
      renderModal();
      await generate(success());

      const copyButton = screen.getByRole("button", {
        name: createMessage(ACCOUNT_RECOVERY.copy),
      });

      expect(copyButton).toBe(screen.getByTestId(IDS.copy));
      fireEvent.click(copyButton);

      expect(copyMock).toHaveBeenCalledTimes(1);
      expect(copyMock).toHaveBeenCalledWith(LINK);
      expect(toastShow).toHaveBeenCalledWith(
        createMessage(ACCOUNT_RECOVERY.copied),
        { kind: "success" },
      );
    });

    it("should_sayCopyFailed_when_clipboardRefuses", async () => {
      copyMock.mockReturnValue(false);
      renderModal();
      await generate(success());

      fireEvent.click(screen.getByTestId(IDS.copy));

      expect(toastShow).toHaveBeenCalledWith(
        createMessage(ACCOUNT_RECOVERY.copyFailed),
        { kind: "error" },
      );
    });

    it("should_showExpiredAndDropTheLink_when_countdownEnds", async () => {
      renderModal();
      await generate(success());

      expect(screen.queryByTestId(IDS.expired)).not.toBeInTheDocument();

      act(() => {
        jest.advanceTimersByTime(FIFTEEN_MINUTES_MS - 1000);
      });

      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);

      // Focus is somewhere else when the link expires.
      screen.getByTestId(IDS.done).focus();

      act(() => {
        jest.advanceTimersByTime(1000);
      });

      const expired = screen.getByTestId(IDS.expired);

      expect(expired).toHaveTextContent(
        createMessage(ACCOUNT_RECOVERY.expired),
      );
      expect(alertRegionOf(expired)).not.toBeNull();
      expect(screen.getByTestId(IDS.result)).toHaveFocus();
      expect(screen.queryByTestId(IDS.link)).not.toBeInTheDocument();
      expect(screen.queryByTestId(IDS.copy)).not.toBeInTheDocument();
      expect(screen.queryByTestId(IDS.shareNote)).not.toBeInTheDocument();
      // The sentence about what the link does is gone with the link.
      expect(screen.getByTestId(IDS.result)).not.toHaveTextContent(
        createMessage(ACCOUNT_RECOVERY.resultRecovery, TARGET_EMAIL),
      );
      expect(document.body.innerHTML).not.toContain("one-time-secret");
    });

    it("should_offerGenerateANewLinkOnlyAfterExpiry", async () => {
      renderModal();
      await generate(success());

      expect(screen.queryByTestId(IDS.generateAnother)).not.toBeInTheDocument();
      expect(screen.getByTestId(IDS.done)).toHaveAttribute("kind", "primary");

      expireTheLink();

      expect(screen.getByTestId(IDS.generateAnother)).toHaveAttribute(
        "kind",
        "primary",
      );
      expect(screen.getByTestId(IDS.done)).toHaveAttribute("kind", "secondary");
    });

    it("should_stayOpen_when_pressedOutsideWhileTheLinkIsLive", async () => {
      const onClose = jest.fn();

      renderModal({ onClose });
      await generate(success());

      pressOutsideTheDialog();

      expect(onClose).not.toHaveBeenCalled();
      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
    });

    it("should_close_when_pressedOutsideOnTheForm", () => {
      const onClose = jest.fn();

      renderModal({ onClose });

      pressOutsideTheDialog();

      expect(onClose).toHaveBeenCalledTimes(1);
    });

    it("should_stayOpen_when_pressedOutsideWhileTheRequestIsPending", async () => {
      const request = pendingResponse();
      const onClose = jest.fn();

      generateLink.mockReturnValue(request.promise);
      renderModal({ onClose });
      fillForm();
      await submitForm();

      pressOutsideTheDialog();

      expect(onClose).not.toHaveBeenCalled();

      await act(async () => {
        request.resolve(success());
      });

      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
    });

    it("should_close_when_pressedOutsideAfterTheRequestFailed", async () => {
      const onClose = jest.fn();

      renderModal({ onClose });
      await generate(failure("generic"));

      pressOutsideTheDialog();

      expect(onClose).toHaveBeenCalledTimes(1);
    });

    it("should_close_when_pressedOutsideAfterTheLinkExpired", async () => {
      const onClose = jest.fn();

      renderModal({ onClose });
      await generate(success());
      expireTheLink();

      pressOutsideTheDialog();

      expect(onClose).toHaveBeenCalledTimes(1);
    });

    it("should_close_when_escapeIsPressedWhileTheLinkIsLive", async () => {
      const onClose = jest.fn();

      renderModal({ onClose });
      await generate(success());

      fireEvent.keyDown(document.body, { key: "Escape" });

      expect(onClose).toHaveBeenCalledTimes(1);
    });

    it("should_showNoCountdownAndKeepTheLink_when_browserClockIsPastExpiry", async () => {
      renderModal();

      await generate(
        success("RECOVERY", new Date(NOW - 60 * 1000).toISOString()),
      );

      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
      expect(screen.queryByTestId(IDS.countdown)).not.toBeInTheDocument();
      expect(screen.queryByTestId(IDS.expired)).not.toBeInTheDocument();
    });

    it("should_dropTheLinkAfterItsLifetime_when_browserClockIsPastExpiry", async () => {
      renderModal();

      // The browser clock is 20 minutes ahead of the server clock.
      await generate(
        success("RECOVERY", new Date(NOW - 5 * 60 * 1000).toISOString()),
      );

      act(() => {
        jest.advanceTimersByTime(FIFTEEN_MINUTES_MS - 1000);
      });

      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
      expect(screen.queryByTestId(IDS.countdown)).not.toBeInTheDocument();
      expect(screen.queryByTestId(IDS.generateAnother)).not.toBeInTheDocument();

      act(() => {
        jest.advanceTimersByTime(1000);
      });

      expect(screen.getByTestId(IDS.expired)).toHaveTextContent(
        createMessage(ACCOUNT_RECOVERY.expired),
      );
      expect(screen.getByTestId(IDS.generateAnother)).toBeInTheDocument();
      expect(screen.queryByTestId(IDS.link)).not.toBeInTheDocument();
      expect(screen.queryByTestId(IDS.copy)).not.toBeInTheDocument();
      expect(document.body.innerHTML).not.toContain("one-time-secret");
    });

    it("should_stayOpen_when_pressedOutsideWhileALinkWithoutCountdownIsOnScreen", async () => {
      const onClose = jest.fn();

      renderModal({ onClose });
      await generate(
        success("RECOVERY", new Date(NOW - 5 * 60 * 1000).toISOString()),
      );

      pressOutsideTheDialog();

      expect(onClose).not.toHaveBeenCalled();
      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
    });

    it("should_returnToTheFormWithTheEmail_when_generateANewLinkClicked", async () => {
      renderModal();
      await generate(success());
      expireTheLink();

      fireEvent.click(screen.getByTestId(IDS.generateAnother));

      expect(emailInput()).toHaveValue(TARGET_EMAIL);
      expect(passwordInput()).toHaveValue("");
      expect(passwordInput()).toHaveFocus();
      expect(document.body.innerHTML).not.toContain("one-time-secret");
    });

    it("should_callOnClose_when_doneClicked", async () => {
      const onClose = jest.fn();

      renderModal({ onClose });
      await generate(success());

      fireEvent.click(screen.getByTestId(IDS.done));

      expect(onClose).toHaveBeenCalledTimes(1);
    });
  });

  describe("focus after closing", () => {
    function addOpener() {
      const opener = document.createElement("button");

      document.body.appendChild(opener);
      opener.focus();

      return opener;
    }

    /** Radix moves focus one timer tick after the dialog closes. */
    function closeTheModal(rerender: (next: HarnessProps) => void) {
      rerender({ isOpen: false });
      act(() => {
        jest.advanceTimersByTime(10);
      });
    }

    it("should_returnFocusToTheElementThatHadIt_when_closed", () => {
      const opener = addOpener();
      const { rerender } = renderModal({ isOpen: false });

      rerender({ isOpen: true });
      expect(emailInput()).toHaveFocus();

      closeTheModal(rerender);

      expect(opener).toHaveFocus();
      opener.remove();
    });

    it("should_leaveFocusToTheDialog_when_theElementThatHadItIsGone", () => {
      const opener = addOpener();
      const focusOpener = jest.spyOn(opener, "focus");
      const { rerender } = renderModal({ isOpen: false });

      rerender({ isOpen: true });
      opener.remove();

      closeTheModal(rerender);

      expect(focusOpener).not.toHaveBeenCalled();
      expect(document.body).toHaveFocus();
    });
  });

  describe("errors", () => {
    it("should_showWrongPasswordOnThePasswordField_when_passwordIsWrong", async () => {
      renderModal();

      await generate(failure("wrongPassword"));

      expect(passwordInput()).toHaveAttribute("aria-invalid", "true");
      expect(describedBy(passwordInput())).toBe(
        `${createMessage(ACCOUNT_RECOVERY.errors.wrongPassword)} ${createMessage(
          ACCOUNT_RECOVERY.passwordHelp,
        )}`,
      );
      expect(
        alertRegionOf(
          screen.getByText(
            createMessage(ACCOUNT_RECOVERY.errors.wrongPassword),
          ),
        ),
      ).not.toBeNull();
      expect(passwordInput()).toHaveValue("");
      expect(passwordInput()).toHaveFocus();
      expect(emailInput()).toHaveValue(TARGET_EMAIL);
      expect(screen.queryByTestId(IDS.error)).not.toBeInTheDocument();
    });

    it("should_showNotEligibleOnTheEmailField_when_accountCannotGetALink", async () => {
      renderModal();

      await generate(failure("notEligible"));

      const message = createMessage(ACCOUNT_RECOVERY.errors.notEligible);

      expect(emailInput()).toHaveAttribute("aria-invalid", "true");
      expect(describedBy(emailInput())).toBe(message);
      expect(alertRegionOf(screen.getByText(message))).not.toBeNull();
      // The password was cleared, so focus goes there.
      expect(passwordInput()).toHaveFocus();
      expect(passwordInput()).toHaveValue("");
      expect(screen.queryByTestId(IDS.error)).not.toBeInTheDocument();

      // The error goes away when the administrator changes the email.
      fireEvent.change(emailInput(), {
        target: { value: "other@example.com" },
      });
      expect(screen.queryByText(message)).not.toBeInTheDocument();
    });

    it("should_showNotEligibleOnTheReadOnlyEmail_when_openedFromAUserRow", async () => {
      renderModal({ email: TARGET_EMAIL });

      await generate(failure("notEligible"), null);

      expect(describedBy(emailInput())).toBe(
        createMessage(ACCOUNT_RECOVERY.errors.notEligible),
      );
      expect(emailInput()).toHaveAttribute("readonly");
      expect(passwordInput()).toHaveFocus();
      expect(passwordInput()).toHaveValue("");
    });

    it("should_makeTheEmailReadOnly_when_theRequestIsPending", async () => {
      const request = pendingResponse();

      generateLink.mockReturnValue(request.promise);
      renderModal();
      fillForm();

      expect(emailInput()).not.toHaveAttribute("readonly");

      await submitForm();

      expect(emailInput()).toHaveAttribute("readonly");

      await act(async () => {
        request.resolve(failure("notEligible"));
      });

      // The email is the one that was sent, so the error is on its field.
      expect(emailInput()).toHaveValue(TARGET_EMAIL);
      expect(describedBy(emailInput())).toBe(
        createMessage(ACCOUNT_RECOVERY.errors.notEligible),
      );
      expect(emailInput()).not.toHaveAttribute("readonly");
    });

    it("should_clearTheWrongPasswordError_when_thePasswordChanges", async () => {
      renderModal();
      await generate(failure("wrongPassword"));

      expect(passwordInput()).toHaveAttribute("aria-invalid", "true");

      fireEvent.change(passwordInput(), { target: { value: "n" } });

      expect(passwordInput()).not.toHaveAttribute("aria-invalid");
      expect(describedBy(passwordInput())).toBe(
        createMessage(ACCOUNT_RECOVERY.passwordHelp),
      );
      expect(
        screen.queryByText(
          createMessage(ACCOUNT_RECOVERY.errors.wrongPassword),
        ),
      ).not.toBeInTheDocument();
    });

    it("should_keepTheEmailError_when_thePasswordChanges", async () => {
      renderModal();
      await generate(failure("notEligible"));

      fireEvent.change(passwordInput(), { target: { value: "n" } });

      expect(emailInput()).toHaveAttribute("aria-invalid", "true");
      expect(describedBy(emailInput())).toBe(
        createMessage(ACCOUNT_RECOVERY.errors.notEligible),
      );
    });

    it("should_keepTheGeneralError_when_thePasswordChanges", async () => {
      renderModal();
      await generate(failure("generic"));

      fireEvent.change(passwordInput(), { target: { value: "n" } });

      expect(screen.getByTestId(IDS.error)).toHaveTextContent(
        createMessage(ACCOUNT_RECOVERY.errors.generic),
      );
    });

    it.each([
      [
        "adminNoPassword",
        createMessage(ACCOUNT_RECOVERY.errors.adminNoPassword, SERVER_COMMAND),
      ],
      [
        "formLoginDisabled",
        createMessage(ACCOUNT_RECOVERY.errors.formLoginDisabled),
      ],
      ["baseUrlNotSet", createMessage(ACCOUNT_RECOVERY.errors.baseUrlNotSet)],
      ["originMismatch", createMessage(ACCOUNT_RECOVERY.errors.originMismatch)],
      ["forbidden", createMessage(ACCOUNT_RECOVERY.errors.forbidden)],
      ["notSupported", createMessage(ACCOUNT_RECOVERY.errors.notSupported)],
      [
        "tooManyAttempts",
        createMessage(ACCOUNT_RECOVERY.errors.tooManyAttempts, SERVER_COMMAND),
      ],
      ["sessionExpired", createMessage(ACCOUNT_RECOVERY.errors.sessionExpired)],
      ["network", createMessage(ACCOUNT_RECOVERY.errors.network)],
      ["generic", createMessage(ACCOUNT_RECOVERY.errors.generic)],
    ] as const)(
      "should_announceThe%sMessageAndClearThePassword",
      async (kind, message) => {
        renderModal();

        await generate(failure(kind));

        const callout = screen.getByTestId(IDS.error);

        expect(callout).toHaveTextContent(message);
        expect(alertRegionOf(callout)).not.toBeNull();
        expect(passwordInput()).toHaveValue("");
        expect(passwordInput()).toHaveFocus();
        expect(emailInput()).toHaveValue(TARGET_EMAIL);
        expect(screen.queryByTestId(IDS.result)).not.toBeInTheDocument();
        // The modal reports the error itself. No toast repeats it.
        expect(toastShow).not.toHaveBeenCalled();
      },
    );

    it("should_nameTheServerCommand_when_administratorHasNoPassword", () => {
      expect(
        createMessage(ACCOUNT_RECOVERY.errors.adminNoPassword, SERVER_COMMAND),
      ).toContain("appsmithctl recover-account");
    });

    it("should_clearTheOldError_when_theNextAttemptStarts", async () => {
      renderModal();
      await generate(failure("generic"));

      let resolve: (value: AccountRecoveryLinkResult) => void = () => {};

      generateLink.mockReturnValue(
        new Promise<AccountRecoveryLinkResult>((r) => {
          resolve = r;
        }),
      );
      fillForm(null);
      await submitForm();

      expect(screen.queryByTestId(IDS.error)).not.toBeInTheDocument();

      await act(async () => {
        resolve(success());
      });

      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);
    });
  });

  describe("credentials", () => {
    it("should_clearTheLink_when_closedAndReopened", async () => {
      const { rerender } = renderModal();

      await generate(success());
      expect(screen.getByTestId(IDS.link)).toHaveValue(LINK);

      rerender({ isOpen: false });

      expect(screen.queryByTestId(IDS.modal)).not.toBeInTheDocument();
      expect(document.body.innerHTML).not.toContain("one-time-secret");

      rerender({ isOpen: true });

      expect(screen.queryByTestId(IDS.result)).not.toBeInTheDocument();
      expect(emailInput()).toHaveValue("");
      expect(passwordInput()).toHaveValue("");
    });

    it("should_clearATypedPassword_when_closedAndReopened", () => {
      const { rerender } = renderModal();

      fillForm();
      rerender({ isOpen: false });
      rerender({ isOpen: true });

      expect(passwordInput()).toHaveValue("");
      expect(emailInput()).toHaveValue("");
    });

    it("should_ignoreTheResponse_when_closedBeforeItArrives", async () => {
      const request = pendingResponse();
      const consoleError = jest.spyOn(console, "error").mockImplementation();

      generateLink.mockReturnValue(request.promise);

      const { rerender } = renderModal();

      fillForm();
      await submitForm();
      rerender({ isOpen: false });

      await act(async () => {
        request.resolve(success());
      });

      // React reports a state update on an unmounted component here when the
      // form does not check that it is still mounted.
      expect(consoleError).not.toHaveBeenCalled();
      expect(document.body.innerHTML).not.toContain("one-time-secret");
    });

    it("should_keepTheLinkAndPasswordOutOfReduxAnalyticsStorageAndLogs", async () => {
      const consoleSpies = (
        ["log", "info", "warn", "error", "debug"] as const
      ).map((level) => jest.spyOn(console, level).mockImplementation());
      const setItem = jest.spyOn(Storage.prototype, "setItem");
      const { store } = renderModal();

      await generate(success());
      fireEvent.click(screen.getByTestId(IDS.copy));

      const secrets = [LINK, "one-time-secret", ADMIN_PASSWORD];
      const leaked = (calls: unknown[][]) =>
        secrets.some((secret) => JSON.stringify(calls).includes(secret));

      // The API mock got the password, so the request did run.
      expect(generateLink).toHaveBeenCalledTimes(1);
      expect(store.getActions()).toEqual([]);
      expect(leaked([[store.getState()]])).toBe(false);
      expect(leaked(logEvent.mock.calls)).toBe(false);
      expect(leaked(toastShow.mock.calls)).toBe(false);
      expect(leaked(setItem.mock.calls)).toBe(false);
      consoleSpies.forEach((spy) => expect(leaked(spy.mock.calls)).toBe(false));
      expect(window.location.href).not.toContain("one-time-secret");
      expect(window.localStorage.length + window.sessionStorage.length).toBe(0);
    });

    it("should_keepThePasswordOutOfReduxAndAnalytics_when_requestFails", async () => {
      const { store } = renderModal();

      await generate(failure("wrongPassword"));

      expect(store.getActions()).toEqual([]);
      expect(JSON.stringify(logEvent.mock.calls)).not.toContain(ADMIN_PASSWORD);
      expect(document.body.innerHTML).not.toContain(ADMIN_PASSWORD);
    });

    it("should_maskThePasswordAndTheLinkInSessionRecordings", async () => {
      renderModal();

      expect(passwordInput().closest(".smartlook-hide")).not.toBeNull();

      await generate(success());

      expect(
        screen.getByTestId(IDS.link).closest(".smartlook-hide"),
      ).not.toBeNull();
    });
  });
});
