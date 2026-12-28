import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import { EVALUATION_VERSION } from "./compile.js";

// The server gives a new app this evaluation version. The MCP creates apps through the import route, which does not
// set it, so the MCP writes the same number into the artifact. If the server raises its number, this test fails and
// the MCP constant must follow.
const SERVER_CONSTANTS = resolve(
  __dirname,
  "../../../../../server/appsmith-server/src/main/java/com/appsmith/server/constants/ce/CommonConstantsCE.java",
);

describe("EVALUATION_VERSION", () => {
  it("matches the evaluation version the server gives a new app", () => {
    const match = readFileSync(SERVER_CONSTANTS, "utf8").match(
      /Integer\s+EVALUATION_VERSION\s*=\s*(\d+)\s*;/,
    );

    expect(match).not.toBeNull();
    expect(EVALUATION_VERSION).toBe(Number(match?.[1]));
  });
});
