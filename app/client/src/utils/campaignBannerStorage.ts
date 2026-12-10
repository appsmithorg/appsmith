import localforage from "localforage";
import log from "loglevel";

export const CAMPAIGN_BANNER_DISMISSED_STORAGE_KEY =
  "CAMPAIGN_BANNER_DISMISSED";

type DismissedByUser = Record<string, string[]>;

// Not localStorage: logout clears it, and dismissals must outlive the session.
const store = localforage.createInstance({ name: "Appsmith" });

const hasOwn = (obj: object, key: string) =>
  Object.prototype.hasOwnProperty.call(obj, key);

const normalizeEmail = (email: string) => email.trim().toLowerCase();

// Reads the stored map of email to dismissed keys. Stored data that is not an
// object is dropped. An entry that is not a list is dropped. Items in a list
// that are not strings are removed. The result has no prototype, so any email
// is a plain key. Rejects when the storage cannot be read.
const readAll = async (): Promise<DismissedByUser> => {
  const result: DismissedByUser = Object.create(null);
  const value = await store.getItem<unknown>(
    CAMPAIGN_BANNER_DISMISSED_STORAGE_KEY,
  );

  if (!value || typeof value !== "object" || Array.isArray(value)) {
    return result;
  }

  for (const [email, keys] of Object.entries(value)) {
    if (Array.isArray(keys)) {
      result[email] = keys.filter(
        (item): item is string => typeof item === "string",
      );
    }
  }

  return result;
};

/** Never rejects. A failed read gives an empty list. */
export const getDismissedCampaignBannerKeys = async (
  email: string,
): Promise<string[]> => {
  try {
    const all = await readAll();
    const id = normalizeEmail(email);

    return hasOwn(all, id) ? all[id] : [];
  } catch {
    // The error is not logged: it can quote the stored text, which holds emails.
    log.warn("Failed to read dismissed campaign banners");

    return [];
  }
};

const addDismissedKey = async (email: string, key: string): Promise<void> => {
  try {
    const all = await readAll();
    const id = normalizeEmail(email);
    const current = hasOwn(all, id) ? all[id] : [];

    if (current.includes(key)) return;

    all[id] = [...current, key];
    await store.setItem(CAMPAIGN_BANNER_DISMISSED_STORAGE_KEY, all);
  } catch {
    // Storage can be unavailable or full. The dismissal then lasts for the
    // current page load only. A failed read also ends here, because a write
    // would erase the other stored dismissals. The error is not logged, as in
    // `getDismissedCampaignBannerKeys`.
    log.warn("Failed to store a dismissed campaign banner");
  }
};

// Each write reads the stored map first, so writes run one after the other.
let lastWrite: Promise<void> = Promise.resolve();

/** Never rejects. A failed write is dropped. */
export const persistDismissedCampaignBannerKey = async (
  email: string,
  key: string,
): Promise<void> => {
  lastWrite = lastWrite.then(async () => addDismissedKey(email, key));

  return lastWrite;
};
