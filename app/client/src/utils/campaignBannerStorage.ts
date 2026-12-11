import localforage from "localforage";
import log from "loglevel";

// Not localStorage: logout clears it, and dismissals must outlive the session.
const store = localforage.createInstance({ name: "Appsmith" });

// Each dismissal is its own entry, so tabs that dismiss banners at the same
// moment cannot overwrite each other. The email is encoded, so it cannot hold
// the `:` that ends the prefix.
const getUserPrefix = (email: string) =>
  `CAMPAIGN_BANNER_DISMISSED:${encodeURIComponent(email.trim().toLowerCase())}:`;

/** Never rejects. A failed read gives an empty list. */
export const getDismissedCampaignBannerKeys = async (
  email: string,
): Promise<string[]> => {
  try {
    const prefix = getUserPrefix(email);
    const entries = await store.keys();

    return entries
      .filter((entry) => entry.startsWith(prefix))
      .map((entry) => entry.slice(prefix.length));
  } catch {
    // The error is not logged: it can quote an entry, which holds an email.
    log.warn("Failed to read dismissed campaign banners");

    return [];
  }
};

/** Never rejects. A failed write is dropped. */
export const persistDismissedCampaignBannerKey = async (
  email: string,
  key: string,
): Promise<void> => {
  try {
    await store.setItem(getUserPrefix(email) + key, true);
  } catch {
    // Storage can be unavailable or full. The dismissal then lasts for the
    // current page load only. The error is not logged, as in
    // `getDismissedCampaignBannerKeys`.
    log.warn("Failed to store a dismissed campaign banner");
  }
};
