import type { Saga } from "redux-saga";
import { runSaga } from "redux-saga";

import WorkspaceApi from "ee/api/WorkspaceApi";
import { uploadWorkspaceLogo } from "ee/actions/workspaceActions";
import { uploadWorkspaceLogoSaga } from "ee/sagas/WorkspaceSagas";

jest.mock("ee/api/WorkspaceApi", () => ({
  __esModule: true,
  default: { saveWorkspaceLogo: jest.fn() },
}));

const saveLogo = WorkspaceApi.saveWorkspaceLogo as jest.Mock;

const run = async (onError: () => void) => {
  const dispatched: unknown[] = [];
  const action = uploadWorkspaceLogo({
    id: "workspace-1",
    logo: new File(["<svg></svg>"], "logo.svg", { type: "image/svg+xml" }),
    progress: jest.fn(),
    onError,
  });

  await runSaga(
    {
      dispatch: (a: unknown) => dispatched.push(a),
      getState: () => ({
        ui: { workspaces: { workspaces: [{ id: "workspace-1" }] } },
      }),
    },
    uploadWorkspaceLogoSaga as Saga,
    action,
  ).toPromise();

  return dispatched;
};

describe("uploadWorkspaceLogoSaga", () => {
  beforeEach(() => {
    saveLogo.mockReset();
    jest.spyOn(console, "error").mockImplementation(() => undefined);
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("calls onError when the server rejects the logo", async () => {
    saveLogo.mockResolvedValue({
      responseMeta: {
        success: false,
        status: 400,
        error: { code: 4000, message: "Unsupported image" },
      },
    });
    const onError = jest.fn();

    await run(onError);

    expect(onError).toHaveBeenCalledTimes(1);
  });

  it("calls onError when the request itself fails", async () => {
    saveLogo.mockRejectedValue(new Error("Network down"));
    const onError = jest.fn();

    await run(onError);

    expect(onError).toHaveBeenCalledTimes(1);
  });

  it("does not call onError when the logo is saved", async () => {
    saveLogo.mockResolvedValue({
      responseMeta: { success: true, status: 200 },
      data: { logoUrl: "/logo" },
    });
    const onError = jest.fn();

    await run(onError);

    expect(onError).not.toHaveBeenCalled();
  });
});
