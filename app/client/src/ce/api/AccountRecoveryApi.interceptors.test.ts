import { rest } from "msw";
import type { SetupServerApi } from "msw/node";
import store from "store";
import AccountRecoveryApi from "ee/api/AccountRecoveryApi";
import { appsmithTelemetry } from "instrumentation";

/**
 * These tests run the real `api/Api` client and its interceptors. Only the
 * server is replaced: `msw` answers the browser request.
 */
// `test/setup.ts` replaces `api/Api` with a stub for every test. These tests
// need the real client.
jest.unmock("api/Api");

const LINKS_URL = "/api/v1/admin/account-recovery/links";

// The `msw` server that `test/setup.ts` starts for every test. It is loaded
// with `require` because `test/setup.ts` is outside the type-checked sources.
// eslint-disable-next-line @typescript-eslint/no-var-requires
const { server } = require("test/setup") as { server: SetupServerApi };

const REQUEST = {
  email: "person@example.com",
  currentPassword: "admin-Passw0rd!",
};
const LINK = "https://appsmith.example.com/user/resetPassword?token=secret";

let sentBody: unknown;

function respond(status: number, body: unknown) {
  server.use(
    rest.post(LINKS_URL, async (req, res, ctx) => {
      sentBody = req.body;

      return typeof body === "string"
        ? res(ctx.status(status), ctx.text(body))
        : res(ctx.status(status), ctx.json(body));
    }),
  );
}

function failWithoutResponse() {
  server.use(
    rest.post(LINKS_URL, (req, res) => res.networkError("Connection lost")),
  );
}

function failureBody(status: number, code: string) {
  return {
    responseMeta: { status, success: false, error: { code, message: "" } },
    data: null,
  };
}

describe("AccountRecoveryApi.generateLink through the interceptors", () => {
  let dispatch: jest.SpyInstance;
  let captureException: jest.SpyInstance;
  let consoleSpies: jest.SpyInstance[];

  beforeEach(() => {
    sentBody = undefined;
    dispatch = jest.spyOn(store, "dispatch").mockImplementation();
    captureException = jest
      .spyOn(appsmithTelemetry, "captureException")
      .mockImplementation();
    consoleSpies = (["log", "info", "warn", "error", "debug"] as const).map(
      (level) => jest.spyOn(console, level).mockImplementation(),
    );
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  /** Nothing the caller, Redux, telemetry or the console gets may hold the password. */
  function expectPasswordWasNotExposed(result: unknown) {
    const seen = JSON.stringify([
      result,
      dispatch.mock.calls,
      captureException.mock.calls,
      ...consoleSpies.map((spy) => spy.mock.calls),
    ]);

    expect(seen).not.toContain(REQUEST.currentPassword);
  }

  it("should_sendTheBodyAndReturnTheLink_when_serverSucceeds", async () => {
    respond(200, {
      responseMeta: { status: 200, success: true },
      data: {
        link: LINK,
        expiresAt: "2026-01-31T10:15:30.123Z",
        type: "RECOVERY",
      },
    });

    const result = await AccountRecoveryApi.generateLink(REQUEST);

    expect(sentBody).toEqual(REQUEST);
    expect(result).toEqual({
      ok: true,
      data: {
        link: LINK,
        expiresAt: "2026-01-31T10:15:30.123Z",
        type: "RECOVERY",
      },
    });
    expect(dispatch).not.toHaveBeenCalled();
  });

  it.each([
    [400, "AE-RCV-4001", "wrongPassword"],
    [400, "AE-RCV-4003", "notEligible"],
    [400, "AE-RCV-4006", "originMismatch"],
    [403, "AE-ACL-4003", "forbidden"],
    [429, "AE-TMR-4029", "tooManyAttempts"],
  ])(
    "should_mapA%iWithCode%s_when_responseHasResponseMeta",
    async (status, code, expected) => {
      respond(status, failureBody(status, code));

      const result = await AccountRecoveryApi.generateLink(REQUEST);

      expect(result).toEqual({ ok: false, error: expected });
      expectPasswordWasNotExposed(result);
    },
  );

  // The shared failure handlers read `response.data.responseMeta` without a
  // guard. So a 4xx whose body has no `responseMeta`, such as a proxy's HTML
  // page or an empty body, makes them throw a TypeError. The HTTP status is
  // lost before `generateLink` sees it, and the result is the generic kind.
  // The status fallback in `toErrorKind` starts to work once those handlers
  // are fixed.
  it.each([
    [403, "<html>blocked by a proxy</html>"],
    [429, "<html>slow down</html>"],
    [403, null],
    [429, null],
  ])(
    "should_returnGenericForA%i_when_bodyHasNoResponseMeta (%s)",
    async (status, body) => {
      respond(status, body);

      const result = await AccountRecoveryApi.generateLink(REQUEST);

      expect(result).toEqual({ ok: false, error: "generic" });
      expectPasswordWasNotExposed(result);
    },
  );

  it("should_returnSessionExpired_when_serverAnswers401", async () => {
    respond(401, failureBody(401, "AE-USR-4001"));

    const result = await AccountRecoveryApi.generateLink(REQUEST);

    expect(result).toEqual({ ok: false, error: "sessionExpired" });
    // The interceptor starts the sign-out. That action must not hold the
    // request.
    expect(dispatch).toHaveBeenCalledTimes(1);
    // Telemetry is told about the 401, without the request.
    expect(captureException).toHaveBeenCalledTimes(1);
    expectPasswordWasNotExposed(result);
  });

  it("should_returnGeneric_when_serverAnswers500", async () => {
    respond(500, failureBody(500, "AE-APP-5000"));

    const result = await AccountRecoveryApi.generateLink(REQUEST);

    expect(result).toEqual({ ok: false, error: "generic" });
    expectPasswordWasNotExposed(result);
  });

  it("should_returnNetworkAndDropTheError_when_requestGetsNoResponse", async () => {
    failWithoutResponse();

    const result = await AccountRecoveryApi.generateLink(REQUEST);

    expect(result).toEqual({ ok: false, error: "network" });
    expectPasswordWasNotExposed(result);
  });

  it("should_returnNetwork_when_browserIsOffline", async () => {
    jest.spyOn(window.navigator, "onLine", "get").mockReturnValue(false);
    failWithoutResponse();

    const result = await AccountRecoveryApi.generateLink(REQUEST);

    expect(result).toEqual({ ok: false, error: "network" });
    expectPasswordWasNotExposed(result);
  });
});
