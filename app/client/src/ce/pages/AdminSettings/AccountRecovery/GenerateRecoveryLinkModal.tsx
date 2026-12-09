import React, {
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from "react";
import { useSelector } from "react-redux";
import styled from "styled-components";
import copy from "copy-to-clipboard";
import {
  Button,
  Callout,
  Input,
  Modal,
  ModalBody,
  ModalContent,
  ModalFooter,
  ModalHeader,
  Text,
  toast,
} from "@appsmith/ads";
import AccountRecoveryApi from "ee/api/AccountRecoveryApi";
import type {
  AccountRecoveryErrorKind,
  AccountRecoveryLinkType,
} from "ee/api/AccountRecoveryApi";
import { ACCOUNT_RECOVERY, createMessage } from "ee/constants/messages";
import { getCurrentUser } from "selectors/usersSelectors";

export const ACCOUNT_RECOVERY_TEST_IDS = {
  modal: "t--account-recovery-modal",
  email: "t--account-recovery-email",
  password: "t--account-recovery-password",
  adminUsername: "t--account-recovery-admin-username",
  shareNote: "t--account-recovery-share-note",
  selfWarning: "t--account-recovery-self-warning",
  error: "t--account-recovery-error",
  submit: "t--account-recovery-submit",
  cancel: "t--account-recovery-cancel",
  result: "t--account-recovery-result",
  link: "t--account-recovery-link",
  copy: "t--account-recovery-copy",
  expiry: "t--account-recovery-expiry",
  countdown: "t--account-recovery-countdown",
  expired: "t--account-recovery-expired",
  generateAnother: "t--account-recovery-generate-another",
  done: "t--account-recovery-done",
};

/**
 * Smartlook leaves elements with this class out of session recordings. The
 * support diagnostics page uses the same class for its password.
 */
const RECORDING_MASK_CLASS = "smartlook-hide";

/**
 * The ads `InputProps` type leaves out `autoComplete`, but `Input` passes
 * every attribute here to the `<input>`.
 */
const CURRENT_PASSWORD_FIELD = { autoComplete: "current-password" };
const NO_AUTOCOMPLETE_FIELD = { autoComplete: "off" };

const COUNTDOWN_TICK_MS = 1000;
/** How long the server keeps a link valid. */
const LINK_LIFETIME_MS = 15 * 60 * 1000;
/** The same width as the invite modal on the users page. */
const MODAL_STYLE = { width: "640px" };
const EMAIL_ERROR_ID = "t--account-recovery-email-error";
const PASSWORD_ERROR_ID = "t--account-recovery-password-error";
const PASSWORD_HELP_ID = "t--account-recovery-password-help";

type FieldError = "email" | "password";

const FIELD_BY_ERROR: Partial<Record<AccountRecoveryErrorKind, FieldError>> = {
  wrongPassword: "password",
  notEligible: "email",
};

interface LinkResult {
  /** Empty once the link has expired. */
  link: string;
  email: string;
  type: AccountRecoveryLinkType;
  expiresAtMs: number;
  /**
   * False when the browser clock is already past `expiresAt` on arrival. The
   * clock is then wrong, so the modal shows no countdown.
   */
  hasCountdown: boolean;
  /**
   * The browser clock time at which the modal drops the link:
   *
   * - With a countdown, this is `expiresAtMs`, or the link lifetime after the
   *   response arrived when that is earlier. A clock that runs behind then
   *   does not keep the link longer than its lifetime.
   * - Without a countdown, this is the link lifetime after the response
   *   arrived. A wrong clock still measures elapsed time.
   */
  dropAtMs: number;
}

const Stack = styled.div`
  display: flex;
  flex-direction: column;
  gap: var(--ads-v2-spaces-4);
`;

/* Fills the modal like the body and footer it wraps, so the body scrolls. */
const Form = styled.form`
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
`;

const Field = styled.div`
  display: flex;
  flex-direction: column;
  gap: var(--ads-v2-spaces-2);
`;

const LinkRow = styled.div`
  display: flex;
  align-items: flex-end;
  gap: var(--ads-v2-spaces-3);

  > :first-child {
    flex: 1;
    min-width: 0;
  }
`;

/*
 * Hidden from sight, but still a field in the form. A password manager reads
 * it to learn whose password the next field holds.
 */
const HiddenUsername = styled.input`
  position: absolute;
  width: 1px;
  height: 1px;
  margin: -1px;
  padding: 0;
  border: 0;
  overflow: hidden;
  clip: rect(0 0 0 0);
  white-space: nowrap;
`;

const ResultRegion = styled(Stack)`
  &:focus-visible {
    outline: var(--ads-v2-border-width-outline) solid
      var(--ads-v2-color-outline);
    outline-offset: var(--ads-v2-offset-outline);
  }
`;

function errorMessage(kind: AccountRecoveryErrorKind): string {
  if (kind === "adminNoPassword" || kind === "tooManyAttempts") {
    return createMessage(
      ACCOUNT_RECOVERY.errors[kind],
      createMessage(ACCOUNT_RECOVERY.serverCommand),
    );
  }

  return createMessage(ACCOUNT_RECOVERY.errors[kind]);
}

function formatTimeLeft(ms: number): string {
  const totalSeconds = Math.max(0, Math.ceil(ms / 1000));
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;

  return `${minutes}:${String(seconds).padStart(2, "0")}`;
}

function formatExpiryTime(ms: number): string {
  return new Date(ms).toLocaleTimeString([], {
    hour: "numeric",
    minute: "2-digit",
  });
}

function selectAll(event: React.FocusEvent<HTMLInputElement>) {
  event.target.select();
}

export interface GenerateRecoveryLinkModalProps {
  isOpen: boolean;
  onClose: () => void;
  /**
   * The account that gets the link. When set, the email field is read-only.
   * When not set, the administrator types the email.
   */
  email?: string;
}

interface ModalFormProps {
  lockedEmail?: string;
  onClose: () => void;
  /**
   * Called with true while a link that has not expired is on screen, and
   * while a request for a link is pending.
   */
  onLiveLinkChange: (isLive: boolean) => void;
}

/**
 * The form and the result. It mounts when the modal opens and unmounts when
 * the modal closes, so each opening starts empty.
 *
 * The administrator's password and the link are credentials. They live only
 * in this component's state:
 *
 * - The component calls the API itself. The usual saga route would put them
 *   in Redux action payloads, which the Redux DevTools and middleware can
 *   read.
 * - They never go to analytics, logs, storage or the URL.
 * - The password is cleared after every attempt. The link is cleared when it
 *   expires. Both are gone when the component unmounts.
 */
function ModalForm(props: ModalFormProps) {
  const { lockedEmail, onClose, onLiveLinkChange } = props;
  const isEmailLocked = lockedEmail !== undefined;
  const currentUser = useSelector(getCurrentUser);
  const [email, setEmail] = useState(lockedEmail ?? "");
  const [password, setPassword] = useState("");
  const [isSubmitting, setIsSubmitting] = useState(false);
  const [error, setError] = useState<AccountRecoveryErrorKind | null>(null);
  const [result, setResult] = useState<LinkResult | null>(null);
  const [timeLeftMs, setTimeLeftMs] = useState(0);
  // Goes up by one on each failed attempt, so focus moves after each one.
  const [failedAttempts, setFailedAttempts] = useState(0);
  const submittingRef = useRef(false);
  const mountedRef = useRef(true);
  const passwordRef = useRef<HTMLInputElement>(null);
  const emailRef = useRef<HTMLInputElement>(null);
  const resultRef = useRef<HTMLDivElement>(null);

  useEffect(function trackMounted() {
    mountedRef.current = true;

    return () => {
      mountedRef.current = false;
    };
  }, []);

  const dropAtMs = result?.dropAtMs;
  const hasResult = result !== null;
  const isLinkOnScreen = hasResult && result.link !== "";

  useEffect(
    function countDownToExpiry() {
      if (!isLinkOnScreen || dropAtMs === undefined) return;

      const tick = () => {
        const left = dropAtMs - Date.now();

        setTimeLeftMs(left);

        if (left <= 0) {
          // An expired link is of no use, so drop it from state.
          setResult((current) => (current ? { ...current, link: "" } : null));
        }
      };

      tick();

      const timer = window.setInterval(tick, COUNTDOWN_TICK_MS);

      return () => window.clearInterval(timer);
    },
    [dropAtMs, isLinkOnScreen],
  );

  const trimmedEmail = email.trim();

  useEffect(
    function reportLiveLink() {
      // A pending request counts. The server may already have replaced the
      // account's previous link, and the new link is about to arrive.
      onLiveLinkChange(isLinkOnScreen || isSubmitting);

      return () => onLiveLinkChange(false);
    },
    [isLinkOnScreen, isSubmitting, onLiveLinkChange],
  );

  useEffect(
    function moveFocus() {
      // Runs when the modal opens, when a link arrives, when the link expires,
      // and when the administrator goes back to the form.
      // The email is read from the field, so typing does not rerun this.
      if (hasResult) resultRef.current?.focus();
      else if (emailRef.current?.value.trim()) passwordRef.current?.focus();
      else emailRef.current?.focus();
    },
    [hasResult, isLinkOnScreen],
  );

  const fieldError = error ? FIELD_BY_ERROR[error] : undefined;

  useEffect(
    function focusPasswordAfterFailure() {
      // The password was cleared, so the administrator types it again.
      if (failedAttempts > 0) passwordRef.current?.focus();
    },
    [failedAttempts],
  );

  const canSubmit = trimmedEmail !== "" && password !== "" && !isSubmitting;
  const isOwnAccount =
    trimmedEmail !== "" &&
    !!currentUser?.email &&
    trimmedEmail.toLowerCase() === currentUser.email.trim().toLowerCase();

  const handleEmailChange = useCallback((value: string) => {
    setEmail(value);
    setError((current) => (current === "notEligible" ? null : current));
  }, []);

  const handlePasswordChange = useCallback((value: string) => {
    setPassword(value);
    setError((current) => (current === "wrongPassword" ? null : current));
  }, []);

  const submit = useCallback(async () => {
    if (submittingRef.current || trimmedEmail === "" || password === "") {
      return;
    }

    submittingRef.current = true;
    setIsSubmitting(true);
    setError(null);

    const response = await AccountRecoveryApi.generateLink({
      email: trimmedEmail,
      currentPassword: password,
    });

    submittingRef.current = false;

    // The modal closed while the request ran. Drop the response.
    if (!mountedRef.current) return;

    setIsSubmitting(false);
    // The password is cleared after every attempt, passed or failed.
    setPassword("");

    if (!response.ok) {
      setError(response.error);
      setFailedAttempts((count) => count + 1);

      return;
    }

    const now = Date.now();
    const parsedExpiry = Date.parse(response.data.expiresAt);
    const left = parsedExpiry - now;
    const hasCountdown = Number.isFinite(parsedExpiry) && left > 0;

    const dropAtMs = hasCountdown
      ? Math.min(parsedExpiry, now + LINK_LIFETIME_MS)
      : now + LINK_LIFETIME_MS;

    setTimeLeftMs(dropAtMs - now);
    setResult({
      link: response.data.link,
      email: trimmedEmail,
      type: response.data.type,
      expiresAtMs: parsedExpiry,
      hasCountdown,
      dropAtMs,
    });
  }, [password, trimmedEmail]);

  const handleSubmit = useCallback(
    (event: React.FormEvent) => {
      event.preventDefault();
      void submit();
    },
    [submit],
  );

  const link = result?.link ?? "";
  const emailError =
    error && fieldError === "email" ? errorMessage(error) : undefined;
  const passwordError =
    error && fieldError === "password" ? errorMessage(error) : undefined;

  const handleCopy = useCallback(() => {
    if (link === "") return;

    if (copy(link)) {
      toast.show(createMessage(ACCOUNT_RECOVERY.copied), { kind: "success" });
    } else {
      toast.show(createMessage(ACCOUNT_RECOVERY.copyFailed), {
        kind: "error",
      });
    }
  }, [link]);

  const handleGenerateAnother = useCallback(() => {
    setResult(null);
    setError(null);
    setPassword("");
  }, []);

  if (result) {
    const isExpired = result.link === "";
    const isActivation = result.type === "ACTIVATION";

    return (
      <>
        <ModalBody>
          <ResultRegion
            aria-label={createMessage(ACCOUNT_RECOVERY.modalTitle)}
            data-testid={ACCOUNT_RECOVERY_TEST_IDS.result}
            ref={resultRef}
            role="group"
            tabIndex={-1}
          >
            {!isExpired && (
              <>
                <Text kind="body-m" renderAs="p">
                  {createMessage(
                    isActivation
                      ? ACCOUNT_RECOVERY.resultActivation
                      : ACCOUNT_RECOVERY.resultRecovery,
                    result.email,
                  )}
                </Text>
                <Callout
                  data-testid={ACCOUNT_RECOVERY_TEST_IDS.shareNote}
                  kind="warning"
                >
                  {createMessage(ACCOUNT_RECOVERY.shareNote)}
                </Callout>
                <LinkRow>
                  <Input
                    {...NO_AUTOCOMPLETE_FIELD}
                    className={RECORDING_MASK_CLASS}
                    data-recording-sensitive=""
                    data-testid={ACCOUNT_RECOVERY_TEST_IDS.link}
                    isReadOnly
                    label={createMessage(
                      isActivation
                        ? ACCOUNT_RECOVERY.activationLinkLabel
                        : ACCOUNT_RECOVERY.recoveryLinkLabel,
                    )}
                    name="account-recovery-link"
                    onFocus={selectAll}
                    size="md"
                    spellCheck={false}
                    value={result.link}
                  />
                  <Button
                    data-testid={ACCOUNT_RECOVERY_TEST_IDS.copy}
                    kind="secondary"
                    onClick={handleCopy}
                    size="md"
                    startIcon="duplicate"
                  >
                    {createMessage(ACCOUNT_RECOVERY.copy)}
                  </Button>
                </LinkRow>
                {Number.isFinite(result.expiresAtMs) && (
                  <Text
                    data-testid={ACCOUNT_RECOVERY_TEST_IDS.expiry}
                    kind="body-m"
                    renderAs="p"
                  >
                    {createMessage(
                      ACCOUNT_RECOVERY.expiresAt,
                      formatExpiryTime(result.expiresAtMs),
                    )}
                    {result.hasCountdown && (
                      <>
                        {" "}
                        <span data-testid={ACCOUNT_RECOVERY_TEST_IDS.countdown}>
                          {createMessage(
                            ACCOUNT_RECOVERY.timeLeft,
                            formatTimeLeft(timeLeftMs),
                          )}
                        </span>
                      </>
                    )}
                  </Text>
                )}
              </>
            )}
            {/* Always rendered, so screen readers announce the expiry. */}
            <div role="alert">
              {isExpired && (
                <Callout
                  data-testid={ACCOUNT_RECOVERY_TEST_IDS.expired}
                  kind="error"
                >
                  {createMessage(ACCOUNT_RECOVERY.expired)}
                </Callout>
              )}
            </div>
          </ResultRegion>
        </ModalBody>
        <ModalFooter>
          <Button
            data-testid={ACCOUNT_RECOVERY_TEST_IDS.done}
            kind={isExpired ? "secondary" : "primary"}
            onClick={onClose}
            size="md"
          >
            {createMessage(ACCOUNT_RECOVERY.done)}
          </Button>
          {/* Offered only after expiry, so a live link is not lost by a slip. */}
          {isExpired && (
            <Button
              data-testid={ACCOUNT_RECOVERY_TEST_IDS.generateAnother}
              kind="primary"
              onClick={handleGenerateAnother}
              size="md"
            >
              {createMessage(ACCOUNT_RECOVERY.generateAnother)}
            </Button>
          )}
        </ModalFooter>
      </>
    );
  }

  return (
    <Form noValidate onSubmit={handleSubmit}>
      <ModalBody>
        <Stack>
          <Text kind="body-m" renderAs="p">
            {createMessage(ACCOUNT_RECOVERY.explanation)}
          </Text>
          <Field>
            <Input
              {...NO_AUTOCOMPLETE_FIELD}
              aria-describedby={emailError ? EMAIL_ERROR_ID : undefined}
              aria-invalid={emailError ? true : undefined}
              data-testid={ACCOUNT_RECOVERY_TEST_IDS.email}
              // Read-only during a request, so an error from the server
              // is always about the email in the field.
              isReadOnly={isEmailLocked || isSubmitting}
              isRequired
              isValid={!emailError}
              label={createMessage(ACCOUNT_RECOVERY.emailLabel)}
              name="account-recovery-email"
              onChange={handleEmailChange}
              ref={emailRef}
              size="md"
              spellCheck={false}
              type="email"
              value={email}
            />
            {/* Always rendered, so screen readers announce a new error. */}
            <div role="alert">
              {emailError && (
                <Text
                  color="var(--ads-v2-colors-control-helper-error-fg)"
                  id={EMAIL_ERROR_ID}
                  kind="body-s"
                >
                  {emailError}
                </Text>
              )}
            </div>
          </Field>
          {isOwnAccount && (
            <Callout
              data-testid={ACCOUNT_RECOVERY_TEST_IDS.selfWarning}
              kind="warning"
            >
              {createMessage(ACCOUNT_RECOVERY.selfWarning)}
            </Callout>
          )}
          <Field>
            {/* Tells a password manager that the password below belongs to
                the signed-in administrator, not to the account email above. */}
            {currentUser?.email && (
              <HiddenUsername
                aria-hidden="true"
                autoComplete="username"
                data-testid={ACCOUNT_RECOVERY_TEST_IDS.adminUsername}
                name="username"
                readOnly
                tabIndex={-1}
                type="text"
                value={currentUser.email}
              />
            )}
            <Input
              {...CURRENT_PASSWORD_FIELD}
              aria-describedby={
                passwordError
                  ? `${PASSWORD_ERROR_ID} ${PASSWORD_HELP_ID}`
                  : PASSWORD_HELP_ID
              }
              aria-invalid={passwordError ? true : undefined}
              className={RECORDING_MASK_CLASS}
              data-recording-sensitive=""
              data-testid={ACCOUNT_RECOVERY_TEST_IDS.password}
              isRequired
              isValid={!passwordError}
              label={createMessage(ACCOUNT_RECOVERY.passwordLabel)}
              name="account-recovery-current-password"
              onChange={handlePasswordChange}
              ref={passwordRef}
              size="md"
              spellCheck={false}
              type="password"
              value={password}
            />
            {/* Always rendered, so screen readers announce a new error. */}
            <div role="alert">
              {passwordError && (
                <Text
                  color="var(--ads-v2-colors-control-helper-error-fg)"
                  id={PASSWORD_ERROR_ID}
                  kind="body-s"
                >
                  {passwordError}
                </Text>
              )}
            </div>
            <Text
              color="var(--ads-v2-color-fg-muted)"
              id={PASSWORD_HELP_ID}
              kind="body-s"
            >
              {createMessage(ACCOUNT_RECOVERY.passwordHelp)}
            </Text>
          </Field>
          {/* Always rendered, so screen readers announce a new error. */}
          <div role="alert">
            {error && !fieldError && (
              <Callout
                data-testid={ACCOUNT_RECOVERY_TEST_IDS.error}
                kind="error"
              >
                {errorMessage(error)}
              </Callout>
            )}
          </div>
        </Stack>
      </ModalBody>
      <ModalFooter>
        <Button
          data-testid={ACCOUNT_RECOVERY_TEST_IDS.cancel}
          kind="secondary"
          onClick={onClose}
          size="md"
        >
          {createMessage(ACCOUNT_RECOVERY.cancel)}
        </Button>
        <Button
          data-testid={ACCOUNT_RECOVERY_TEST_IDS.submit}
          isDisabled={!canSubmit}
          isLoading={isSubmitting}
          kind="primary"
          size="md"
          type="submit"
        >
          {createMessage(ACCOUNT_RECOVERY.generate)}
        </Button>
      </ModalFooter>
    </Form>
  );
}

/**
 * Lets an instance administrator generate a one-time recovery or activation
 * link for an account. Show it only when `isAccountRecoveryAvailable` is true.
 */
export function GenerateRecoveryLinkModal(
  props: GenerateRecoveryLinkModalProps,
) {
  const { email, isOpen, onClose } = props;
  const handleOpenChange = useCallback(
    (open: boolean) => {
      if (!open) onClose();
    },
    [onClose],
  );

  const hasLiveLinkRef = useRef(false);
  const handleLiveLinkChange = useCallback((isLive: boolean) => {
    hasLiveLinkRef.current = isLive;
  }, []);

  // A click outside must not close the dialog while it shows a live link or
  // waits for one, because the link cannot be shown again. Esc, Cancel and
  // Done still close it.
  const keepOpenWithLiveLink = useCallback((event: Event) => {
    if (hasLiveLinkRef.current) event.preventDefault();
  }, []);

  // `ModalForm` moves focus to its first empty field when it mounts.
  const keepFormFocus = useCallback((event: Event) => {
    event.preventDefault();
  }, []);

  // The modal opens from a button or a menu item, not from a Radix trigger.
  // So Radix does not know where to put focus when the modal closes.
  const openerRef = useRef<HTMLElement | null>(null);

  useLayoutEffect(
    function rememberOpener() {
      // A layout effect runs before `ModalForm` moves focus into the modal.
      const focused = document.activeElement;

      if (
        isOpen &&
        focused instanceof HTMLElement &&
        focused !== document.body
      ) {
        openerRef.current = focused;
      }
    },
    [isOpen],
  );

  const returnFocusToOpener = useCallback((event: Event) => {
    const opener = openerRef.current;

    openerRef.current = null;

    // A menu item that opened the modal is gone by now. Focus then stays where
    // Radix leaves it, which is the page body.
    if (!opener?.isConnected) return;

    event.preventDefault();
    opener.focus();
  }, []);

  const title = createMessage(ACCOUNT_RECOVERY.modalTitle);

  return (
    <Modal onOpenChange={handleOpenChange} open={isOpen}>
      <ModalContent
        // Radix points `aria-labelledby` at a `Dialog.Title`. `ModalHeader`
        // renders a plain heading, so that element does not exist. Name the
        // dialog with the title text instead.
        aria-label={title}
        aria-labelledby={undefined}
        data-testid={ACCOUNT_RECOVERY_TEST_IDS.modal}
        onCloseAutoFocus={returnFocusToOpener}
        onInteractOutside={keepOpenWithLiveLink}
        onOpenAutoFocus={keepFormFocus}
        style={MODAL_STYLE}
      >
        <ModalHeader>{title}</ModalHeader>
        <ModalForm
          lockedEmail={email}
          onClose={onClose}
          onLiveLinkChange={handleLiveLinkChange}
        />
      </ModalContent>
    </Modal>
  );
}

export default GenerateRecoveryLinkModal;
