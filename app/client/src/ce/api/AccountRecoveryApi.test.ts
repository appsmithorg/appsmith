import Api from "api/Api";
import AccountRecoveryApi from "ee/api/AccountRecoveryApi";

jest.mock("api/Api", () => {
  class MockApi {
    static post = jest.fn();
  }

  return { __esModule: true, default: MockApi };
});

const post = Api.post as jest.Mock;

const REQUEST = {
  email: "person@example.com",
  currentPassword: "admin-Passw0rd!",
};
const LINK = "https://appsmith.example.com/user/resetPassword?token=secret";

function failure(status: number, code: string, message = "") {
  return {
    responseMeta: { status, success: false, error: { code, message } },
    data: null,
  };
}

describe("AccountRecoveryApi.generateLink", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("should_postEmailAndCurrentPassword_when_called", async () => {
    post.mockResolvedValue(failure(400, "x"));

    await AccountRecoveryApi.generateLink(REQUEST);

    expect(post).toHaveBeenCalledTimes(1);
    expect(post).toHaveBeenCalledWith("v1/admin/account-recovery/links", {
      email: REQUEST.email,
      currentPassword: REQUEST.currentPassword,
    });
  });

  it("should_returnOnlyTheLinkFields_when_serverSucceeds", async () => {
    post.mockResolvedValue({
      responseMeta: { status: 200, success: true },
      data: {
        link: LINK,
        expiresAt: "2026-01-31T10:15:30.123Z",
        type: "ACTIVATION",
        extra: "dropped",
      },
    });

    const result = await AccountRecoveryApi.generateLink(REQUEST);

    expect(result).toEqual({
      ok: true,
      data: {
        link: LINK,
        expiresAt: "2026-01-31T10:15:30.123Z",
        type: "ACTIVATION",
      },
    });
  });

  it.each([
    ["no link", { expiresAt: "2026-01-31T10:15:30Z", type: "RECOVERY" }],
    [
      "an unknown type",
      { link: LINK, expiresAt: "2026-01-31T10:15:30Z", type: "OTHER" },
    ],
    ["no data", null],
    [
      "a link of only spaces",
      { link: " \t\n", expiresAt: "2026-01-31T10:15:30Z", type: "RECOVERY" },
    ],
    ["an empty expiry time", { link: LINK, expiresAt: "", type: "RECOVERY" }],
    [
      "an expiry time that is not a date",
      { link: LINK, expiresAt: "soon", type: "RECOVERY" },
    ],
  ])("should_returnGeneric_when_successHas %s", async (_name, data) => {
    post.mockResolvedValue({
      responseMeta: { status: 200, success: true },
      data,
    });

    expect(await AccountRecoveryApi.generateLink(REQUEST)).toEqual({
      ok: false,
      error: "generic",
    });
  });

  it.each([
    [400, "AE-RCV-4001", "", "wrongPassword"],
    [400, "AE-RCV-4002", "", "adminNoPassword"],
    [400, "AE-RCV-4003", "", "notEligible"],
    [400, "AE-RCV-4004", "", "formLoginDisabled"],
    [400, "AE-RCV-4005", "", "baseUrlNotSet"],
    [403, "AE-ACL-4003", "", "forbidden"],
    [403, "other", "", "forbidden"],
    [400, "AE-APP-4007", "", "notSupported"],
    [429, "AE-TMR-4029", "", "tooManyAttempts"],
    [429, "other", "", "tooManyAttempts"],
    [400, "AE-RCV-4006", "", "originMismatch"],
    // The server's text is not matched. Only the code decides.
    [
      400,
      "AE-BAD-4000",
      "Bad request: Origin header does not match APPSMITH_BASE_URL configuration.",
      "generic",
    ],
    [400, "AE-APP-4000", "", "generic"],
  ])(
    "should_mapStatus%iCode%s_toErrorKind",
    async (status, code, message, expected) => {
      post.mockResolvedValue(failure(status, code, message));

      expect(await AccountRecoveryApi.generateLink(REQUEST)).toEqual({
        ok: false,
        error: expected,
      });
    },
  );

  it.each([
    [403, "toString", "forbidden"],
    [429, "constructor", "tooManyAttempts"],
    [400, "hasOwnProperty", "generic"],
  ])(
    "should_mapStatus%i_when_codeIsTheObjectProperty_%s",
    async (status, code, expected) => {
      post.mockResolvedValue(failure(status, code));

      expect(await AccountRecoveryApi.generateLink(REQUEST)).toEqual({
        ok: false,
        error: expected,
      });
    },
  );

  it("should_returnSessionExpired_when_interceptorRejectsA401", async () => {
    post.mockRejectedValue({ code: "REQUEST_NOT_AUTHORIZED" });

    expect(await AccountRecoveryApi.generateLink(REQUEST)).toEqual({
      ok: false,
      error: "sessionExpired",
    });
  });

  it.each([
    [403, "forbidden"],
    [429, "tooManyAttempts"],
    [400, "generic"],
  ])(
    "should_mapStatus%i_when_axiosErrorHasNoResponseMeta",
    async (status, expected) => {
      // The interceptors resolve with the Axios error in this case.
      post.mockResolvedValue({
        code: "ERR_BAD_REQUEST",
        response: { status, data: "<html></html>" },
        config: { data: JSON.stringify(REQUEST) },
      });

      expect(await AccountRecoveryApi.generateLink(REQUEST)).toEqual({
        ok: false,
        error: expected,
      });
    },
  );

  it.each([["ERR_NETWORK"], ["ECONNABORTED"], ["REQUEST_TIMEOUT"]])(
    "should_returnNetwork_when_errorCodeIs%sAndThereIsNoResponse",
    async (code) => {
      post.mockRejectedValue({ code, config: { data: "{}" } });

      expect(await AccountRecoveryApi.generateLink(REQUEST)).toEqual({
        ok: false,
        error: "network",
      });
    },
  );

  it("should_dropTheRejectedError_when_itHoldsTheRequestBody", async () => {
    // The interceptors reject a timeout or a 500 with a copy of the Axios
    // error. Its `config.data` is the request body, password included.
    post.mockRejectedValue({
      code: "SERVER_ERROR",
      message: "Internal server error",
      config: { data: JSON.stringify(REQUEST) },
    });

    const result = await AccountRecoveryApi.generateLink(REQUEST);

    expect(result).toEqual({ ok: false, error: "generic" });
    expect(JSON.stringify(result)).not.toContain(REQUEST.currentPassword);
  });
});
