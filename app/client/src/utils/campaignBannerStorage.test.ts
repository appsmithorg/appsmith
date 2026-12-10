import localforage from "localforage";
import log from "loglevel";
import {
  CAMPAIGN_BANNER_DISMISSED_STORAGE_KEY,
  getDismissedCampaignBannerKeys,
  persistDismissedCampaignBannerKey,
} from "./campaignBannerStorage";

// jsdom has no IndexedDB, so the real localforage would write to localStorage.
// Each name gets one in-memory store, which keeps copies, as IndexedDB does.
jest.mock("localforage", () => {
  const createStore = () => {
    const items = new Map<string, string>();

    return {
      clear: async () => items.clear(),
      getItem: async (key: string) => JSON.parse(items.get(key) ?? "null"),
      setItem: async (key: string, value: unknown) => {
        items.set(key, JSON.stringify(value));
      },
    };
  };
  const stores = new Map<string, ReturnType<typeof createStore>>();

  return {
    __esModule: true,
    default: {
      createInstance: ({ name }: { name: string }) => {
        if (!stores.has(name)) stores.set(name, createStore());

        return stores.get(name);
      },
    },
  };
});

const store = localforage.createInstance({ name: "Appsmith" });
const stored = async () => store.getItem(CAMPAIGN_BANNER_DISMISSED_STORAGE_KEY);
const storeValue = async (value: unknown) =>
  store.setItem(CAMPAIGN_BANNER_DISMISSED_STORAGE_KEY, value);

describe("campaignBannerStorage", () => {
  beforeEach(async () => {
    jest.restoreAllMocks();
    window.localStorage.clear();
    await store.clear();
  });

  it("round trips a key regardless of email case", async () => {
    await persistDismissedCampaignBannerKey("Jane@Acme.com", "a");
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "a",
    ]);
  });

  it("stores in localforage, so clearing localStorage keeps the data", async () => {
    await persistDismissedCampaignBannerKey("jane@acme.com", "a");
    expect(await stored()).toEqual({ "jane@acme.com": ["a"] });

    window.localStorage.clear();
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "a",
    ]);
  });

  it("keeps keys per user", async () => {
    await persistDismissedCampaignBannerKey("jane@acme.com", "a");
    expect(await getDismissedCampaignBannerKeys("john@acme.com")).toEqual([]);
    await persistDismissedCampaignBannerKey("john@acme.com", "b");
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "a",
    ]);
  });

  it("stores a key once", async () => {
    await persistDismissedCampaignBannerKey("jane@acme.com", "a");
    await persistDismissedCampaignBannerKey("jane@acme.com", "a");
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "a",
    ]);
  });

  it("keeps all dismissals that start at the same time", async () => {
    await Promise.all([
      persistDismissedCampaignBannerKey("jane@acme.com", "a"),
      persistDismissedCampaignBannerKey("jane@acme.com", "b"),
      persistDismissedCampaignBannerKey("john@acme.com", "c"),
    ]);

    expect(await stored()).toEqual({
      "jane@acme.com": ["a", "b"],
      "john@acme.com": ["c"],
    });
  });

  it.each([
    ["a list", [1, 2]],
    ["an entry that is not a list", { "jane@acme.com": "x" }],
    ["null", null],
    ["a string", "str"],
    ["a number", 5],
  ])(
    "returns [] for %s and writes a valid object after",
    async (_name, value) => {
      await storeValue(value);
      expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([]);

      await persistDismissedCampaignBannerKey("jane@acme.com", "a");
      expect(await stored()).toEqual({ "jane@acme.com": ["a"] });
    },
  );

  it("drops non-string entries from a stored list", async () => {
    await storeValue({ "jane@acme.com": ["a", 1, null, "b"] });
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "a",
      "b",
    ]);
  });

  it("returns [] when a read fails and logs no error or email", async () => {
    const warn = jest.spyOn(log, "warn").mockImplementation(() => undefined);

    jest.spyOn(store, "getItem").mockRejectedValue(new Error("jane@acme.com"));

    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([]);
    expect(warn.mock.calls).toEqual([
      ["Failed to read dismissed campaign banners"],
    ]);
  });

  it("drops a failed write, logs no error or email, and runs the next write", async () => {
    const warn = jest.spyOn(log, "warn").mockImplementation(() => undefined);

    jest
      .spyOn(store, "setItem")
      .mockRejectedValueOnce(new Error("jane@acme.com"));

    await Promise.all([
      persistDismissedCampaignBannerKey("jane@acme.com", "a"),
      persistDismissedCampaignBannerKey("jane@acme.com", "b"),
    ]);

    expect(warn.mock.calls).toEqual([
      ["Failed to store a dismissed campaign banner"],
    ]);
    expect(await stored()).toEqual({ "jane@acme.com": ["b"] });
  });

  it("writes nothing when the read before the write fails", async () => {
    const warn = jest.spyOn(log, "warn").mockImplementation(() => undefined);

    await storeValue({ "john@acme.com": ["x"] });
    jest
      .spyOn(store, "getItem")
      .mockRejectedValueOnce(new Error("jane@acme.com"));
    await persistDismissedCampaignBannerKey("jane@acme.com", "a");

    expect(await stored()).toEqual({ "john@acme.com": ["x"] });
    expect(warn.mock.calls).toEqual([
      ["Failed to store a dismissed campaign banner"],
    ]);
  });

  it.each(["__proto__", "constructor", "toString", "hasOwnProperty"])(
    "handles the email %s",
    async (email) => {
      expect(await getDismissedCampaignBannerKeys(email)).toEqual([]);
      await persistDismissedCampaignBannerKey(email, "a");
      await persistDismissedCampaignBannerKey("jane@acme.com", "b");
      expect(await getDismissedCampaignBannerKeys(email)).toEqual(["a"]);
      expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
        "b",
      ]);
      expect(({} as Record<string, unknown>).a).toBeUndefined();
      expect(Object.prototype).not.toHaveProperty("a");
    },
  );

  it("reads a stored __proto__ own key without polluting", async () => {
    await storeValue(JSON.parse('{"__proto__":["x"]}'));
    expect(await getDismissedCampaignBannerKeys("__proto__")).toEqual(["x"]);
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([]);
  });
});
