import { createHash } from "node:crypto";
import { z } from "zod";
import { canonicalStableSerialize } from "./semantic.js";

// The canvas sizes an application can store. The names match the server's values.
export const CANVAS_SIZES = [
  "FLUID",
  "DESKTOP",
  "TABLET_LARGE",
  "TABLET",
  "MOBILE",
] as const;

export const canvasSizeSchema = z.enum(CANVAS_SIZES);

export type CanvasSize = z.infer<typeof canvasSizeSchema>;

// What a read returns when the application stores no canvas size, or one that is not in the list.
const DEFAULT_CANVAS_SIZE: CanvasSize = "FLUID";

export interface CanvasSizeProjection {
  size: CanvasSize;
  revision: string;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

// Maps a stored value to one of the known names. Returns undefined for any other value, so a stored string is
// never passed on as it is.
export function knownCanvasSize(value: unknown): CanvasSize | undefined {
  const parsed = canvasSizeSchema.safeParse(value);

  return parsed.success ? parsed.data : undefined;
}

// True when the value is an application object. A string, a number, an array, null and undefined are not.
export function isApplicationObject(
  application: unknown,
): application is Record<string, unknown> {
  return isRecord(application);
}

// True when the application uses the fixed layout.
//  - No application detail, no positioning and no positioning type all count as fixed.
//  - Any positioning type other than FIXED does not.
//  - A value that is not an application object does not. For example a string.
export function usesFixedLayout(application: unknown): boolean {
  if (!isRecord(application)) return false;

  const detail = application.applicationDetail;

  if (!isRecord(detail)) return true;

  const positioning = detail.appPositioning;

  if (!isRecord(positioning)) return true;

  const type = positioning.type;

  return type === undefined || type === null || type === "FIXED";
}

// The revision covers the application id and the projected size only. No other field of the application can
// change it or be read back from it.
export function fingerprintCanvasSize(
  applicationId: string,
  size: CanvasSize,
): string {
  return createHash("sha256")
    .update(canonicalStableSerialize({ applicationId, size }), "utf8")
    .digest("hex");
}

// Projects a server-fetched application into its canvas size and a revision. Nothing else from the application
// is returned.
export function projectCanvasSize(
  applicationId: string,
  application: unknown,
): CanvasSizeProjection {
  const layout = isRecord(application) ? application.appLayout : undefined;
  const size =
    knownCanvasSize(isRecord(layout) ? layout.type : undefined) ??
    DEFAULT_CANVAS_SIZE;

  return { size, revision: fingerprintCanvasSize(applicationId, size) };
}

// Builds the body of PUT /api/v1/applications/{id}/app-layout. It holds the parsed size and nothing else.
export function buildCanvasSizeUpdatePayload(sizeInput: unknown): {
  type: CanvasSize;
} {
  return { type: canvasSizeSchema.parse(sizeInput) };
}
