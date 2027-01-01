import ReplayCanvas from "entities/Replay/ReplayEntity/ReplayCanvas";
import type { Canvas } from "entities/Replay/ReplayEntity/ReplayCanvas";
import type { EvalWorkerSyncRequest } from "../../types";
import { CANVAS, replayMap } from "../evalTree";
import { redo, undo } from "../replay";

jest.mock("../evalTree", () => ({ CANVAS: "canvas", replayMap: {} }));

const canvasWith = (text: string) =>
  ({
    widgets: { text1: { widgetId: "text1", text } },
    theme: {},
  }) as unknown as Canvas;

const requestFor = (entityId?: string) =>
  ({ data: { entityId } }) as EvalWorkerSyncRequest;

describe("undo and redo handlers", () => {
  beforeEach(() => {
    const canvas = new ReplayCanvas(canvasWith("before"));

    canvas.update(canvasWith("after"));
    replayMap![CANVAS] = canvas;
  });

  // The URL of an editor can have no entity id. The id is then an empty string.
  it.each([
    ["the canvas id", CANVAS],
    ["an empty id", ""],
    ["no id", undefined],
  ])("use the history of the canvas for %s", (_name, entityId) => {
    expect(undo(requestFor(entityId))?.replayEntity).toEqual(
      canvasWith("before"),
    );
    expect(redo(requestFor(entityId))?.replayEntity).toEqual(
      canvasWith("after"),
    );
  });

  it("do nothing for an id that has no history", () => {
    expect(undo(requestFor("unknown"))).toBeUndefined();
    expect(redo(requestFor("unknown"))).toBeUndefined();
  });
});
