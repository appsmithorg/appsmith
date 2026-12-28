import axios, { AxiosError } from "axios";
import type { InternalAxiosRequestConfig } from "axios";
import { multicastChannel, runSaga as runReduxSaga } from "redux-saga";
import type { Task } from "redux-saga";
import { call } from "redux-saga/effects";
import { expectSaga } from "redux-saga-test-plan";
import * as matchers from "redux-saga-test-plan/matchers";

import Api from "api/Api";
import {
  apiFailureResponseInterceptor,
  apiSuccessResponseInterceptor,
} from "api/interceptors";
import {
  ReduxActionErrorTypes,
  ReduxActionTypes,
} from "ee/constants/ReduxActionConstants";
import type { ReduxAction } from "actions/ReduxActionTypes";
import {
  getAction,
  getCurrentPageNameByActionId,
  getDatasource,
  getPlugin,
} from "ee/selectors/entitiesSelector";
import { getCurrentEnvironmentDetails } from "ee/selectors/environmentSelectors";
import { updateAction } from "actions/pluginActionActions";
import type { Action } from "entities/Action";
import { APP_MODE } from "entities/App";
import { getAppMode } from "ee/selectors/applicationSelectors";
import {
  executePluginActionSaga,
  getActionTimeout,
  runActionSaga,
} from "./PluginActionSaga";
import { PluginActionExecutionError } from "./errorUtils";
import * as traces from "instrumentation/generateTraces";

const ACL_NO_ACCESS_MESSAGE =
  "You do not have access to this environment. Please contact your workspace administrator to gain access";

// An AppsmithException response: only responseMeta, no `data`
const errorEnvelope = (status: number) => ({
  responseMeta: {
    status,
    success: false,
    error: { code: 4028, message: ACL_NO_ACCESS_MESSAGE },
  },
});

const pluginAction = {
  id: "action-id",
  baseId: "base-action-id",
  name: "GetInvoices",
  jsonPathKeys: [],
  confirmBeforeExecute: false,
} as unknown as Action;

// Stubs the execute request with a fixed HTTP response and passes it through
// the real response interceptors. test/setup replaces the Api client with an
// empty class, so the saga's Api.post call is routed to this instance.
function respondToExecuteWith(status: number, data: unknown) {
  const http = axios.create({
    adapter: async (config: InternalAxiosRequestConfig) => {
      const response = { status, statusText: "", headers: {}, config, data };

      if (status >= 200 && status < 300) {
        return response;
      }

      throw new AxiosError(
        `Request failed with status code ${status}`,
        AxiosError.ERR_BAD_REQUEST,
        config,
        {},
        response,
      );
    },
  });

  http.interceptors.response.use(
    apiSuccessResponseInterceptor,
    apiFailureResponseInterceptor,
  );

  Api.post = async (url, body, _queryParams, config) =>
    http.post(url, body, config);
}

// Returns the error the saga throws, so the test can also inspect its effects
function* executeAndCatch() {
  try {
    yield call(executePluginActionSaga, pluginAction);
  } catch (error) {
    return error;
  }
}

const runSaga = async (saga: () => Generator) =>
  expectSaga(saga)
    .provide([
      [matchers.select.selector(getAppMode), APP_MODE.PUBLISHED],
      [matchers.select.selector(getActionTimeout), undefined],
    ])
    .run({ silenceTimeout: true });

describe("executePluginActionSaga", () => {
  afterEach(() => {
    delete (Api as { post?: unknown }).post;
  });

  it.each([401, 403, 500])(
    "throws the server's message when a %i execute response is an error envelope without data",
    async (status) => {
      respondToExecuteWith(status, errorEnvelope(status));

      const { returnValue: error } = await runSaga(executeAndCatch);

      expect(error).toBeInstanceOf(PluginActionExecutionError);
      expect(error.message).toBe(ACL_NO_ACCESS_MESSAGE);
    },
  );

  it("does not show a toast for an error envelope, leaving that to the callers", async () => {
    respondToExecuteWith(401, errorEnvelope(401));

    const { effects } = await runSaga(executeAndCatch);
    const apiErrors = effects.put
      .map((effect) => effect.payload.action)
      .filter(({ type }) => type === ReduxActionErrorTypes.API_ERROR);

    expect(apiErrors).toHaveLength(1);
    expect(apiErrors[0].payload.show).toBe(false);
  });

  it("returns an error result when the plugin reports a failed execution", async () => {
    respondToExecuteWith(200, {
      responseMeta: { status: 200, success: true },
      data: {
        isExecutionSuccess: false,
        statusCode: "PE-PGS-5000",
        body: 'relation "invoices" does not exist',
        headers: {},
        request: {},
      },
    });

    const { returnValue } = await runSaga(function* () {
      return yield call(executePluginActionSaga, pluginAction);
    });

    expect(returnValue.isError).toBe(true);
    expect(returnValue.payload.body).toBe('relation "invoices" does not exist');
  });
});

describe("runActionSaga save ordering", () => {
  const tasks: Task[] = [];

  afterEach(() => {
    tasks.forEach((task) => task.cancel());
    tasks.length = 0;
    jest.restoreAllMocks();
  });

  function startRun(
    isSaving: boolean,
    isDirty: boolean,
    synchronousSaveResult?: ReduxAction<unknown>,
  ) {
    const channel = multicastChannel();
    const dispatched: ReduxAction<unknown>[] = [];
    // Stop at the real execution boundary, without making an HTTP request or
    // running unrelated response handling. Save waits use the real runtime.
    const execute = jest.fn(async () => new Promise(() => {}));
    const selections = new Map<unknown, unknown>([
      [getCurrentEnvironmentDetails, { id: "env-id", name: "Production" }],
      [getAction, pluginAction],
      [getPlugin, undefined],
      [getDatasource, undefined],
      [getCurrentPageNameByActionId, "Page1"],
    ]);
    const task = runReduxSaga(
      {
        channel,
        dispatch: (action: ReduxAction<unknown>) => {
          dispatched.push(action);

          if (
            action.type === ReduxActionTypes.BATCHED_UPDATE &&
            synchronousSaveResult
          ) {
            channel.put(synchronousSaveResult);
          }
        },
        getState: () => ({
          ui: {
            pluginActionEditor: {
              isSaving: { [pluginAction.id]: isSaving },
              isDirty: { [pluginAction.id]: isDirty },
            },
          },
        }),
        effectMiddlewares: [
          (next) => (effect) => {
            if (
              effect.type === "SELECT" &&
              selections.has(effect.payload.selector)
            ) {
              return next(call(() => selections.get(effect.payload.selector)));
            }

            if (
              effect.type === "CALL" &&
              effect.payload.fn === executePluginActionSaga
            ) {
              return next(call(execute));
            }

            return next(effect);
          },
        ],
      },
      runActionSaga,
      {
        type: ReduxActionTypes.RUN_ACTION_REQUEST,
        payload: { id: pluginAction.id, skipOpeningDebugger: true },
      },
    );

    tasks.push(task);

    return { channel, dispatched, execute, task };
  }

  it.each([false, true])(
    "waits for an already-saving action without a duplicate save (dirty: %s)",
    (isDirty) => {
      const { channel, dispatched, execute } = startRun(true, isDirty);

      expect(execute).not.toHaveBeenCalled();
      expect(dispatched).toEqual([]);

      channel.put({
        type: ReduxActionTypes.UPDATE_ACTION_SUCCESS,
        payload: { data: { id: pluginAction.id } },
      });

      expect(execute).toHaveBeenCalledTimes(1);
    },
  );

  it("ignores save completions for other actions", () => {
    const { channel, execute } = startRun(true, false);

    channel.put({
      type: ReduxActionErrorTypes.UPDATE_ACTION_ERROR,
      payload: { id: "other-action", error: new Error("Save failed") },
    });
    expect(execute).not.toHaveBeenCalled();

    channel.put({
      type: ReduxActionTypes.UPDATE_ACTION_SUCCESS,
      payload: { data: { id: "other-action" } },
    });
    expect(execute).not.toHaveBeenCalled();

    channel.put({
      type: ReduxActionTypes.UPDATE_ACTION_SUCCESS,
      payload: { data: { id: pluginAction.id } },
    });
    expect(execute).toHaveBeenCalledTimes(1);
  });

  it("aborts execution and clears the running state when saving this action fails", async () => {
    const endSpan = jest.spyOn(traces, "endSpan");
    const { channel, dispatched, execute, task } = startRun(true, false);

    channel.put({
      type: ReduxActionErrorTypes.UPDATE_ACTION_ERROR,
      payload: { id: pluginAction.id, error: new Error("Save failed") },
    });

    expect(dispatched).toContainEqual({
      type: ReduxActionErrorTypes.RUN_ACTION_ERROR,
      payload: {
        id: pluginAction.id,
        error: {
          name: "ActionSaveError",
          message: "Unable to execute action because saving failed.",
        },
        show: false,
      },
    });
    expect(execute).not.toHaveBeenCalled();
    expect(endSpan).toHaveBeenCalledTimes(1);
    expect(task.isRunning()).toBe(false);
    await task.toPromise();
  });

  it("saves a dirty action and waits for its own completion before executing", () => {
    const { channel, dispatched, execute } = startRun(false, true);

    expect(dispatched).toEqual([updateAction({ id: pluginAction.id })]);
    expect(execute).not.toHaveBeenCalled();

    channel.put({
      type: ReduxActionTypes.UPDATE_ACTION_SUCCESS,
      payload: { data: { id: "other-action" } },
    });
    expect(execute).not.toHaveBeenCalled();

    channel.put({
      type: ReduxActionTypes.UPDATE_ACTION_SUCCESS,
      payload: { data: { id: pluginAction.id } },
    });
    expect(execute).toHaveBeenCalledTimes(1);
    expect(dispatched).toHaveLength(1);
  });

  it("executes a clean action immediately without requesting a save", () => {
    const { dispatched, execute } = startRun(false, false);

    expect(execute).toHaveBeenCalledTimes(1);
    expect(dispatched).toEqual([]);
  });

  it("does not lose a save completion delivered while dispatching the update", () => {
    const { execute } = startRun(false, true, {
      type: ReduxActionTypes.UPDATE_ACTION_SUCCESS,
      payload: { data: { id: pluginAction.id } },
    });

    expect(execute).toHaveBeenCalledTimes(1);
  });
});
