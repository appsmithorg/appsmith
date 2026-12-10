import localforage from "localforage";
import log from "loglevel";
import {
  getDismissedCampaignBannerKeys,
  persistDismissedCampaignBannerKey,
} from "./campaignBannerStorage";

// jsdom has no IndexedDB, so the real localforage would write to localStorage.
// Each name gets one in-memory store, which keeps copies, as IndexedDB does.
// The stores are global, so a second copy of the module shares them, as a
// second tab does.
jest.mock("localforage", () => {
  const createStore = () => {
    const items = new Map<string, string>();

    return {
      clear: async () => items.clear(),
      keys: async () => Array.from(items.keys()),
      setItem: async (key: string, value: unknown) => {
        items.set(key, JSON.stringify(value));
      },
    };
  };
  const shared = globalThis as unknown as {
    mockStores?: Map<string, ReturnType<typeof createStore>>;
  };
  const stores = (shared.mockStores ??= new Map());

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

describe("campaignBannerStorage", () => {
  beforeEach(async () => {
    jest.restoreAllMocks();
    window.localStorage.clear();
    await store.clear();
  });

  it("round trips a key regardless of email case", async () => {
    await persistDismissedCampaignBannerKey(" Jane@Acme.com ", "a");
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "a",
    ]);
  });

  it("stores in localforage, so clearing localStorage keeps the data", async () => {
    await persistDismissedCampaignBannerKey("jane@acme.com", "a");
    expect(await store.keys()).toHaveLength(1);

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

    expect(
      (await getDismissedCampaignBannerKeys("jane@acme.com")).sort(),
    ).toEqual(["a", "b"]);
    expect(await getDismissedCampaignBannerKeys("john@acme.com")).toEqual([
      "c",
    ]);
  });

  it("keeps dismissals that start at the same time in two tabs", async () => {
    let persistInOtherTab = persistDismissedCampaignBannerKey;

    jest.isolateModules(() => {
      persistInOtherTab = jest.requireActual(
        "./campaignBannerStorage",
      ).persistDismissedCampaignBannerKey;
    });

    expect(persistInOtherTab).not.toBe(persistDismissedCampaignBannerKey);

    await Promise.all([
      persistDismissedCampaignBannerKey("jane@acme.com", "a"),
      persistInOtherTab("jane@acme.com", "b"),
    ]);

    expect(
      (await getDismissedCampaignBannerKeys("jane@acme.com")).sort(),
    ).toEqual(["a", "b"]);
  });

  it("ignores the other entries of the store", async () => {
    await store.setItem("RECENT_TEMPLATES", ["x"]);
    await persistDismissedCampaignBannerKey("jane@acme.com", "a");

    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "a",
    ]);
  });

  it("keeps a separator in an email or a key apart from its neighbours", async () => {
    await persistDismissedCampaignBannerKey("jane", "acme:a");
    await persistDismissedCampaignBannerKey("jane:acme", "b");
    await persistDismissedCampaignBannerKey("jane%3Aacme", "c");

    expect(await getDismissedCampaignBannerKeys("jane")).toEqual(["acme:a"]);
    expect(await getDismissedCampaignBannerKeys("jane:acme")).toEqual(["b"]);
    expect(await getDismissedCampaignBannerKeys("jane%3Aacme")).toEqual(["c"]);
  });

  it.each(["__proto__", "constructor"])(
    "handles %s as an email and as a key",
    async (name) => {
      expect(await getDismissedCampaignBannerKeys(name)).toEqual([]);
      await persistDismissedCampaignBannerKey(name, name);
      expect(await getDismissedCampaignBannerKeys(name)).toEqual([name]);
    },
  );

  it("returns [] when a read fails and logs no error or email", async () => {
    const warn = jest.spyOn(log, "warn").mockImplementation(() => undefined);

    jest.spyOn(store, "keys").mockRejectedValue(new Error("jane@acme.com"));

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
    expect(await getDismissedCampaignBannerKeys("jane@acme.com")).toEqual([
      "b",
    ]);
  });

  // A lone surrogate cannot be URI-encoded.
  it("does not reject for an email that cannot be encoded", async () => {
    jest.spyOn(log, "warn").mockImplementation(() => undefined);

    await persistDismissedCampaignBannerKey("\ud800", "a");
    expect(await getDismissedCampaignBannerKeys("\ud800")).toEqual([]);
  });
});
