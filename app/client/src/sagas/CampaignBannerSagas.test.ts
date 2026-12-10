import localforage from "localforage";
import log from "loglevel";
import { runSaga, stdChannel } from "redux-saga";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import CampaignBannerApi from "api/CampaignBannerApi";
import * as storage from "utils/campaignBannerStorage";
import {
  dismissCampaignBanner,
  fetchCampaignBanners,
  fetchCampaignBannersSuccess,
} from "actions/campaignBannerActions";
import campaignBannerSagasListener, {
  dismissCampaignBannerSaga,
  fetchCampaignBannersSaga,
} from "./CampaignBannerSagas";

jest.mock("localforage", () => {
  const instance = { getItem: jest.fn(), setItem: jest.fn() };

  return { __esModule: true, default: { createInstance: () => instance } };
});

const state = { ui: { users: { currentUser: { email: "jane@acme.com" } } } };

const run = async (saga: () => Generator, getState = () => state) => {
  const dispatched: { type: string; payload?: unknown }[] = [];

  await runSaga(
    { dispatch: (a: { type: string }) => dispatched.push(a), getState },
    saga as () => Generator,
  ).toPromise();

  return dispatched;
};

const ok = (data: unknown) => ({
  responseMeta: { status: 200, success: true },
  data,
});

describe("CampaignBannerSagas", () => {
  beforeEach(() => {
    jest.restoreAllMocks();
  });

  describe("fetchCampaignBannersSaga", () => {
    it("puts success with banners and stored dismissals", async () => {
      const banners = [{ key: "a", title: "A" }];

      jest
        .spyOn(CampaignBannerApi, "fetchBanners")
        .mockResolvedValue(ok(banners) as never);
      const read = jest
        .spyOn(storage, "getDismissedCampaignBannerKeys")
        .mockResolvedValue(["z"]);
      const dispatched = await run(fetchCampaignBannersSaga);

      expect(read).toHaveBeenCalledWith("jane@acme.com");
      expect(dispatched).toEqual([
        fetchCampaignBannersSuccess({ banners, dismissedKeys: ["z"] }),
      ]);
    });

    it("shows the banners when the stored dismissals cannot be read", async () => {
      const banners = [{ key: "a", title: "A" }];
      const { getItem } = localforage.createInstance({});

      jest.spyOn(log, "warn").mockImplementation(() => undefined);
      (getItem as jest.Mock).mockRejectedValue(new Error("denied"));
      jest
        .spyOn(CampaignBannerApi, "fetchBanners")
        .mockResolvedValue(ok(banners) as never);

      expect(await run(fetchCampaignBannersSaga)).toEqual([
        fetchCampaignBannersSuccess({ banners, dismissedKeys: [] }),
      ]);
      expect(getItem).toHaveBeenCalledTimes(1);
    });

    it("drops items without a non-blank string key", async () => {
      jest
        .spyOn(CampaignBannerApi, "fetchBanners")
        .mockResolvedValue(
          ok([
            { key: "a", title: "A" },
            { key: " ", title: "A" },
            { key: 1, title: "A" },
            { title: "A" },
            null,
          ]) as never,
        );
      jest
        .spyOn(storage, "getDismissedCampaignBannerKeys")
        .mockResolvedValue([]);
      const dispatched = await run(fetchCampaignBannersSaga);

      expect(dispatched).toEqual([
        fetchCampaignBannersSuccess({
          banners: [{ key: "a", title: "A" }],
          dismissedKeys: [],
        }),
      ]);
    });

    it("drops items without visible text and keeps the next ones", async () => {
      const titleOnly = { key: "title", title: "A", body: null };
      const bodyOnly = { key: "body", title: " ", body: "B" };

      jest
        .spyOn(CampaignBannerApi, "fetchBanners")
        .mockResolvedValue(
          ok([
            { key: "missing" },
            { key: "null", title: null, body: null },
            { key: "empty", title: "", body: "" },
            { key: "blank", title: " ", body: "\n\t " },
            { key: "not-a-string", title: 1, body: {} },
            { key: "label-only", title: null, ctaLabel: "Upgrade" },
            titleOnly,
            bodyOnly,
          ]) as never,
        );
      jest
        .spyOn(storage, "getDismissedCampaignBannerKeys")
        .mockResolvedValue([]);
      const dispatched = await run(fetchCampaignBannersSaga);

      expect(dispatched).toEqual([
        fetchCampaignBannersSuccess({
          banners: [titleOnly, bodyOnly],
          dismissedKeys: [],
        }),
      ]);
    });

    it("puts no success and does not throw on a failed response", async () => {
      jest.spyOn(log, "error").mockImplementation(() => undefined);
      jest.spyOn(CampaignBannerApi, "fetchBanners").mockResolvedValue({
        responseMeta: { status: 500, success: false, error: { message: "x" } },
      } as never);
      const dispatched = await run(fetchCampaignBannersSaga);

      expect(dispatched.map((a) => a.type)).not.toContain(
        ReduxActionTypes.FETCH_CAMPAIGN_BANNERS_SUCCESS,
      );
      expect(dispatched).toHaveLength(1);
      expect(dispatched[0]).toMatchObject({
        type: "API_ERROR",
        payload: { show: false },
      });
    });

    it("puts nothing on an aborted connection", async () => {
      jest
        .spyOn(CampaignBannerApi, "fetchBanners")
        .mockResolvedValue({ code: "ECONNABORTED" } as never);

      expect(await run(fetchCampaignBannersSaga)).toEqual([]);
    });

    it("logs, puts nothing and does not throw when the API throws", async () => {
      const error = new Error("boom");
      const logError = jest
        .spyOn(log, "error")
        .mockImplementation(() => undefined);

      jest.spyOn(CampaignBannerApi, "fetchBanners").mockRejectedValue(error);

      expect(await run(fetchCampaignBannersSaga)).toEqual([]);
      expect(logError.mock.calls).toEqual([
        ["Failed to fetch campaign banners", error],
      ]);
    });
  });

  describe("dismissCampaignBannerSaga", () => {
    const dismiss = async (dismissMode?: string | null) =>
      run(function* () {
        yield* dismissCampaignBannerSaga(
          dismissCampaignBanner({ key: "a", dismissMode }),
        ) as Generator;
      } as never);

    it("persists on FOREVER", async () => {
      const persist = jest
        .spyOn(storage, "persistDismissedCampaignBannerKey")
        .mockResolvedValue(undefined);

      await dismiss("FOREVER");
      expect(persist).toHaveBeenCalledWith("jane@acme.com", "a");
    });

    it.each(["UNTIL_NEXT_LOAD", "NONE", "weird", null, undefined])(
      "does not persist for %s",
      async (mode) => {
        const persist = jest
          .spyOn(storage, "persistDismissedCampaignBannerKey")
          .mockResolvedValue(undefined);

        await dismiss(mode);
        expect(persist).not.toHaveBeenCalled();
      },
    );
  });

  describe("campaignBannerSagasListener", () => {
    const runListener = async (action: { type: string }) => {
      const channel = stdChannel();
      const dispatched: { type: string }[] = [];
      const task = runSaga(
        {
          channel,
          dispatch: (a: { type: string }) => dispatched.push(a),
          getState: () => state,
        },
        campaignBannerSagasListener,
      );

      channel.put(action);
      await new Promise((resolve) => setTimeout(resolve));
      task.cancel();

      return dispatched;
    };

    it("fetches the banners on FETCH_CAMPAIGN_BANNERS_INIT", async () => {
      const banners = [{ key: "a", title: "A" }];

      jest
        .spyOn(CampaignBannerApi, "fetchBanners")
        .mockResolvedValue(ok(banners) as never);
      jest
        .spyOn(storage, "getDismissedCampaignBannerKeys")
        .mockResolvedValue([]);

      expect(await runListener(fetchCampaignBanners())).toEqual([
        fetchCampaignBannersSuccess({ banners, dismissedKeys: [] }),
      ]);
    });

    it("persists the dismissal on DISMISS_CAMPAIGN_BANNER", async () => {
      const persist = jest
        .spyOn(storage, "persistDismissedCampaignBannerKey")
        .mockResolvedValue(undefined);

      await runListener(
        dismissCampaignBanner({ key: "a", dismissMode: "FOREVER" }),
      );

      expect(persist).toHaveBeenCalledWith("jane@acme.com", "a");
    });
  });
});
