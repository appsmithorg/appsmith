import Api from "api/Api";
import {
  AXIOS_CONNECTION_ABORTED_CODE,
  ERROR_CODES,
} from "ee/constants/ApiConstants";

export type AccountRecoveryLinkType = "RECOVERY" | "ACTIVATION";

export interface AccountRecoveryLinkRequest {
  /** The email of the account that gets the link. */
  email: string;
  /** The signed-in administrator's own current password. */
  currentPassword: string;
}

export interface AccountRecoveryLink {
  link: string;
  /** ISO-8601 text, for example `2026-01-31T10:15:30.123Z`. */
  expiresAt: string;
  type: AccountRecoveryLinkType;
}

export type AccountRecoveryErrorKind =
  | "wrongPassword"
  | "adminNoPassword"
  | "notEligible"
  | "formLoginDisabled"
  | "baseUrlNotSet"
  | "originMismatch"
  | "forbidden"
  | "notSupported"
  | "tooManyAttempts"
  | "sessionExpired"
  | "network"
  | "generic";

export type AccountRecoveryLinkResult =
  | { ok: true; data: AccountRecoveryLink }
  | { ok: false; error: AccountRecoveryErrorKind };

const ERROR_KIND_BY_CODE: Record<string, AccountRecoveryErrorKind> = {
  "AE-RCV-4001": "wrongPassword",
  "AE-RCV-4002": "adminNoPassword",
  "AE-RCV-4003": "notEligible",
  "AE-RCV-4004": "formLoginDisabled",
  "AE-RCV-4005": "baseUrlNotSet",
  "AE-RCV-4006": "originMismatch",
  "AE-ACL-4003": "forbidden",
  "AE-APP-4007": "notSupported",
  "AE-TMR-4029": "tooManyAttempts",
};

const ERROR_KIND_BY_STATUS: Record<number, AccountRecoveryErrorKind> = {
  403: "forbidden",
  429: "tooManyAttempts",
};

/** Axios sets this code when the request got no response at all. */
const AXIOS_NETWORK_ERROR_CODE = "ERR_NETWORK";
const NETWORK_ERROR_CODES: unknown[] = [
  AXIOS_NETWORK_ERROR_CODE,
  AXIOS_CONNECTION_ABORTED_CODE,
  ERROR_CODES.REQUEST_TIMEOUT,
];
const LINK_TYPES: unknown[] = ["RECOVERY", "ACTIVATION"];

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function toLink(data: unknown): AccountRecoveryLink | null {
  if (!isRecord(data)) return null;

  const { expiresAt, link, type } = data;

  if (typeof link !== "string" || link.trim() === "") return null;

  if (typeof expiresAt !== "string") return null;

  if (!Number.isFinite(Date.parse(expiresAt))) return null;

  if (!LINK_TYPES.includes(type)) return null;

  return { link, expiresAt, type: type as AccountRecoveryLinkType };
}

/**
 * Maps what the interceptors give back for a failed request to an error kind.
 * The value is one of these:
 *
 * - A `ResponseDTO` body with a `responseMeta`. The error code decides.
 * - An Axios error, or a copy of one. This happens when the response has no
 *   `responseMeta`, or when there is no response. The HTTP status or the
 *   Axios code decides.
 */
function toErrorKind(failure: unknown): AccountRecoveryErrorKind {
  if (!isRecord(failure)) return "generic";

  // The interceptors reject a 401 with this code after they start the sign-out.
  if (failure.code === ERROR_CODES.REQUEST_NOT_AUTHORISED) {
    return "sessionExpired";
  }

  const meta = isRecord(failure.responseMeta) ? failure.responseMeta : {};
  const error = isRecord(meta.error) ? meta.error : {};
  const code = typeof error.code === "string" ? error.code : "";

  // An own key only. A code such as "toString" must not match `Object.prototype`.
  if (Object.prototype.hasOwnProperty.call(ERROR_KIND_BY_CODE, code)) {
    return ERROR_KIND_BY_CODE[code];
  }

  const httpResponse = isRecord(failure.response) ? failure.response : {};
  const status =
    typeof meta.status === "number" ? meta.status : httpResponse.status;

  if (typeof status === "number" && ERROR_KIND_BY_STATUS[status]) {
    return ERROR_KIND_BY_STATUS[status];
  }

  const hasNoResponse = !isRecord(failure.response) && !failure.responseMeta;

  if (
    hasNoResponse &&
    (NETWORK_ERROR_CODES.includes(failure.code) || !window.navigator.onLine)
  ) {
    return "network";
  }

  return "generic";
}

class AccountRecoveryApi extends Api {
  static baseUrl = "v1/admin/account-recovery";

  /**
   * Asks the server for a one-time link for the account with this email.
   *
   * The request holds the administrator's password and the response holds the
   * link. Both are credentials. So this method never throws and never returns
   * the raw response or error:
   *
   * - On success it returns only `link`, `expiresAt` and `type`.
   * - On failure it returns only an error kind. A rejected request carries the
   *   Axios config, and that config holds the password. Dropping the error
   *   here keeps it away from callers, logs and telemetry.
   */
  static async generateLink(
    request: AccountRecoveryLinkRequest,
  ): Promise<AccountRecoveryLinkResult> {
    try {
      // The interceptors resolve with the `ResponseDTO` body. A 4xx response
      // that has a `responseMeta` also resolves.
      const response: unknown = await Api.post(
        `${AccountRecoveryApi.baseUrl}/links`,
        request,
      );

      if (
        isRecord(response) &&
        isRecord(response.responseMeta) &&
        response.responseMeta.success === true
      ) {
        const data = toLink(response.data);

        return data ? { ok: true, data } : { ok: false, error: "generic" };
      }

      return { ok: false, error: toErrorKind(response) };
    } catch (error) {
      return { ok: false, error: toErrorKind(error) };
    }
  }
}

export default AccountRecoveryApi;
