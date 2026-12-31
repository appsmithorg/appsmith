// Import from `ee/sagas`, not `ce/sagas`: loading `ce/sagas` first breaks on an
// import cycle.
import { sagas } from "ee/sagas";
import campaignBannerSagasListener from "sagas/CampaignBannerSagas";

describe("sagas", () => {
  it("runs the campaign banner listener", () => {
    expect(sagas).toContain(campaignBannerSagasListener);
  });
});
