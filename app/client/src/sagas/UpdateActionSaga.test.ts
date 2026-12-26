import { applyMiddleware, combineReducers, createStore } from "redux";
import createSagaMiddleware from "redux-saga";
import type { Task } from "redux-saga";
import { all, call, takeLatest } from "redux-saga/effects";
import type { ReduxAction } from "actions/ReduxActionTypes";
import { runAction } from "actions/pluginActionActions";
import { AXIOS_CONNECTION_ABORTED_CODE } from "ee/constants/ApiConstants";
import {
  ReduxActionErrorTypes,
  ReduxActionTypes,
} from "ee/constants/ReduxActionConstants";
import { updateActionAPICall } from "ee/sagas/ApiCallerSagas";
import {
  getAction,
  getCurrentPageNameByActionId,
  getDatasource,
  getPlugin,
} from "ee/selectors/entitiesSelector";
import { getCurrentEnvironmentDetails } from "ee/selectors/environmentSelectors";
import type { Action } from "entities/Action";
import { PluginType } from "entities/Plugin";
import pluginActionEditorReducer from "PluginActionEditor/store/pluginEditorReducer";
import {
  executePluginActionSaga,
  runActionSaga,
} from "./ActionExecution/PluginActionSaga";
import { watchActionSagas } from "./ActionSagas";

interface PendingSave {
  id: string;
  succeed: () => void;
  fail: () => void;
  abort: () => void;
}

describe("action saves", () => {
  let rootTask: Task;

  afterEach(() => rootTask.cancel());

  // Runs the real save watcher, run saga and editor reducer. Only the HTTP
  // calls, analytics and unrelated selectors are replaced.
  function setup() {
    const saves: PendingSave[] = [];
    const executed: string[] = [];
    const dispatched: ReduxAction<unknown>[] = [];

    const sagaMiddleware = createSagaMiddleware({
      effectMiddlewares: [
        (next) => (effect) => {
          if (effect?.type === "SELECT") {
            const { args, selector } = effect.payload;
            const selections = new Map<unknown, unknown>([
              [getCurrentEnvironmentDetails, { id: "env-id", name: "Prod" }],
              [getAction, { id: args[0], pluginType: PluginType.DB }],
              [getPlugin, undefined],
              [getDatasource, undefined],
              [getCurrentPageNameByActionId, "Page1"],
            ]);

            if (selections.has(selector)) {
              return next(call(() => selections.get(selector)));
            }
          }

          if (effect?.type === "CALL") {
            const { args, fn } = effect.payload;

            if (fn === updateActionAPICall) {
              const action: Action = args[0];

              return next(
                call(
                  async () =>
                    new Promise((resolve, reject) => {
                      saves.push({
                        id: action.id,
                        succeed: () =>
                          resolve({
                            data: action,
                            responseMeta: { status: 200, success: true },
                          }),
                        fail: () => reject(new Error("Save failed")),
                        // The failure interceptor resolves with the error when
                        // the browser aborts a request.
                        abort: () =>
                          resolve({
                            code: AXIOS_CONNECTION_ABORTED_CODE,
                            message: "Request aborted",
                          }),
                      });
                    }),
                ),
              );
            }

            if (fn === executePluginActionSaga) {
              executed.push(args[0].id);

              return next(call(async () => new Promise(() => {})));
            }
          }

          return next(effect);
        },
      ],
    });

    const store = createStore(
      combineReducers({
        ui: combineReducers({ pluginActionEditor: pluginActionEditorReducer }),
      }),
      applyMiddleware(sagaMiddleware, () => (next) => (action) => {
        dispatched.push(action);

        return next(action);
      }),
    );

    rootTask = sagaMiddleware.run(function* () {
      yield all([
        call(watchActionSagas),
        takeLatest(ReduxActionTypes.RUN_ACTION_REQUEST, runActionSaga),
      ]);
    });

    return {
      saves,
      executed,
      isSaving: (id: string) =>
        store.getState().ui.pluginActionEditor.isSaving[id],
      save: (id: string) =>
        store.dispatch({
          type: ReduxActionTypes.UPDATE_ACTION_INIT,
          payload: { id },
        }),
      run: (id: string) => store.dispatch(runAction(id, undefined, true)),
      results: () =>
        dispatched
          .filter(({ type }) =>
            [
              ReduxActionTypes.UPDATE_ACTION_SUCCESS,
              ReduxActionErrorTypes.UPDATE_ACTION_ERROR,
              ReduxActionErrorTypes.RUN_ACTION_ERROR,
            ].includes(type),
          )
          .map(({ type }) => type),
    };
  }

  const flush = async () => new Promise((resolve) => setTimeout(resolve, 0));

  it("runs an action whose save was followed by a save of another action", async () => {
    const { executed, isSaving, run, save, saves } = setup();

    save("action-a");
    save("action-b");
    expect(saves.map(({ id }) => id)).toEqual(["action-a", "action-b"]);

    run("action-a");
    saves[1].succeed();
    await flush();
    expect(isSaving("action-b")).toBe(false);
    expect(executed).toEqual([]);

    saves[0].succeed();
    await flush();
    expect(isSaving("action-a")).toBe(false);
    expect(executed).toEqual(["action-a"]);
  });

  it("reports a failed save after a save of another action starts", async () => {
    const { isSaving, results, save, saves } = setup();

    save("action-a");
    save("action-b");
    saves[0].fail();
    await flush();

    expect(isSaving("action-a")).toBe(false);
    expect(isSaving("action-b")).toBe(true);
    expect(results()).toEqual([ReduxActionErrorTypes.UPDATE_ACTION_ERROR]);
  });

  it("ends a waiting run when the browser aborts the save", async () => {
    const { executed, isSaving, results, run, save, saves } = setup();

    save("action-a");
    run("action-a");
    saves[0].abort();
    await flush();

    expect(isSaving("action-a")).toBe(false);
    expect(executed).toEqual([]);
    expect(results()).toEqual([
      ReduxActionErrorTypes.UPDATE_ACTION_ERROR,
      ReduxActionErrorTypes.RUN_ACTION_ERROR,
    ]);
  });

  it("uses only the latest save of the same action", async () => {
    const { executed, isSaving, results, run, save, saves } = setup();

    save("action-a");
    save("action-a");
    run("action-a");

    saves[0].succeed();
    await flush();
    expect(isSaving("action-a")).toBe(true);
    expect(results()).toEqual([]);
    expect(executed).toEqual([]);

    saves[1].succeed();
    await flush();
    expect(isSaving("action-a")).toBe(false);
    expect(results()).toEqual([ReduxActionTypes.UPDATE_ACTION_SUCCESS]);
    expect(executed).toEqual(["action-a"]);
  });
});
