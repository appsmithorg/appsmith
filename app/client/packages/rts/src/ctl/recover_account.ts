import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import * as readline from "node:readline/promises";

// This command handles three secrets: the email, the proof and the link.
//
// - It reads the email from the terminal, never from the command line.
// - It starts no other process after it reads the email, so no secret is in a
//   process argument or environment. Before that, index.ts starts one process
//   to read the env file.
// - It prints with console only. It does not use logger.ts, which also writes
//   to a log file.
// - It never prints a response body or an error object.

const DEFAULT_BACKEND_ORIGIN = "http://127.0.0.1:8080";
const RECOVERY_PATH = "/internal/v1/account-recovery";
const PROOF_FILE_NAME = "account-recovery-proof.json";
const PROOF_LIFETIME_MS = 60_000;
const REQUEST_TIMEOUT_MS = 10_000;
const MAX_RESPONSE_BYTES = 64 * 1024;

const SSO_ACCOUNT_CODE = "AE-RCV-4008";
const BASE_URL_NOT_SET_CODE = "AE-RCV-4005";
const NO_LINK = "No link was generated.";
// Starts on a new line, because the cursor is still on the line of the question.
const PROMPT_CLOSED = `\nThe prompt was closed. ${NO_LINK}`;

const MESSAGE_BY_ERROR_CODE: Record<string, string> = {
  // One text for every reason, so the command does not show which accounts exist.
  "AE-RCV-4003": `${NO_LINK} The email must belong to an instance administrator.`,
  "AE-RCV-4004":
    `${NO_LINK} Form login is turned off.\n` +
    "Run `appsmithctl enable-form-login` first. Then run this command again.",
  // The command shows this text only after the operator entered an address.
  [BASE_URL_NOT_SET_CODE]:
    `${NO_LINK} The base URL of this instance is not set, and the server did not accept the address that you entered.\n` +
    "Set APPSMITH_BASE_URL and restart Appsmith. Then run this command again.",
  "AE-RCV-4007":
    `${NO_LINK} The server could not confirm that this command ran inside the Appsmith container.\n` +
    "The command and the server must share the same TMP directory and run as the same user.\n" +
    "The TMP directory must be a real directory that only the server's user can write to.\n" +
    "The server log names the check that failed.",
};

const SERVER_NOT_RUNNING =
  `${NO_LINK} The Appsmith server is not running or not ready.\n` +
  "This command needs the running server. Start Appsmith, wait until it is ready, then run this command again.\n" +
  "The server must listen on the loopback address. Check `APPSMITH_SERVER_ADDRESS`.";

const ADDRESS_NOT_VALID =
  `${NO_LINK} The address is not valid.\n` +
  "Enter the scheme and the host. Add the port when there is one. For example: https://appsmith.example.com\n" +
  "Do not add a path, a query or a user name.";

const HEADING_BY_LINK_TYPE: Record<string, string> = {
  RECOVERY: "Recovery link:",
  ACTIVATION: "Activation link:",
  SSO_LOCAL_PASSWORD: "Link to set a local password:",
};

interface RecoveryLink {
  link: string;
  expiresAt: unknown;
  type: unknown;
}

interface RecoveryResponse {
  status: number;
  /**
   * True when the response has HTTP status 200 and reports success. The server
   * then saved a link, also when `link` is null.
   */
  serverReportedSuccess: boolean;
  /**
   * The link from a successful response. It is null when there is none, or
   * when `toSafeLink` refused it.
   */
  link: RecoveryLink | null;
  /** The Appsmith error code, or "" when the response has none. */
  errorCode: string;
}

// These three requests can have reached the server:
//
// - a request that timed out
// - a request whose response started and then broke off
// - a request that was pending when the operator closed the prompt
//
// So these texts do not say that no link was generated.
const LINK_MAY_EXIST =
  "The server may have generated a link all the same. If it did, that link replaced the earlier link of the account.\n" +
  "Run this command again to get a new link.";

const SERVER_TIMED_OUT = `The command did not get a link. The server did not answer in time.\n${LINK_MAY_EXIST}`;

const RESPONSE_INTERRUPTED = `The command did not get a link. The connection to the server closed before the answer was complete.\n${LINK_MAY_EXIST}`;

const PROMPT_CLOSED_AFTER_REQUEST = `The prompt was closed. The command shows no link.\n${LINK_MAY_EXIST}`;

// The server reported success, but `toSafeLink` refused the link. The server
// saved that link, so these texts do not say that no link was generated.
const LINK_NOT_SHOWN =
  "The server reported that it generated a link, but this command does not show it.";
const EARLIER_LINK_REPLACED =
  "The earlier link of the account may have been replaced.";

const LINK_NOT_SHOWN_FOR_BASE_URL =
  `${LINK_NOT_SHOWN}\n` +
  "This command shows a link only when it starts with `APPSMITH_BASE_URL`.\n" +
  `${EARLIER_LINK_REPLACED}\n` +
  "Set `APPSMITH_BASE_URL` to the same value for this command and for the server. Then run this command again to get a new link.";

const LINK_NOT_SHOWN_FOR_ENTERED_ADDRESS =
  `${LINK_NOT_SHOWN}\n` +
  "This command shows a link only when it starts with the address that you entered.\n" +
  `${EARLIER_LINK_REPLACED}\n` +
  "Run this command again to get a new link. Enter the address that people use to open Appsmith.";

/** A failure with a message that is safe to show to the operator. */
class OperatorError extends Error {}

/**
 * The command got no usable answer, but the request may have reached the
 * server. The message is `SERVER_TIMED_OUT`, `RESPONSE_INTERRUPTED` or
 * `PROMPT_CLOSED_AFTER_REQUEST`.
 */
class AnswerNotReceived extends Error {}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

/**
 * The URL of the recovery route on the backend. It is always a loopback address.
 *
 * - `APPSMITH_API_BASE_URL` is used only for its host and port, and only when
 *   it is an `http` URL with a port whose host is `localhost`, `127.x.x.x` or
 *   `[::1]`.
 * - `localhost` becomes `127.0.0.1`, so the request never depends on a name lookup.
 * - In every other case the URL is `http://127.0.0.1:8080`.
 */
export function getRecoveryUrl(): URL {
  const fallback = new URL(RECOVERY_PATH, DEFAULT_BACKEND_ORIGIN);
  let configured: URL;

  try {
    configured = new URL(process.env.APPSMITH_API_BASE_URL ?? "");
  } catch {
    return fallback;
  }

  if (configured.protocol !== "http:" || !configured.port) return fallback;

  const { hostname } = configured;
  let host: string;

  if (hostname === "localhost") host = "127.0.0.1";
  else if (/^127(\.\d{1,3}){3}$/.test(hostname) || hostname === "[::1]") {
    host = hostname;
  } else return fallback;

  return new URL(RECOVERY_PATH, `http://${host}:${configured.port}`);
}

function getProofFilePath(): string {
  return path.join(process.env.TMP || "/tmp/appsmith", PROOF_FILE_NAME);
}

/**
 * Creates a new one-time proof and writes its SHA-256 to the proof file. The
 * server reads the file to confirm that the request comes from this container.
 * Returns the proof as 64 lowercase hex characters.
 *
 * The file is created with mode 0600 and never has a wider mode. The `wx` flag
 * fails when the path exists, also when it is a symbolic link, so the command
 * never writes through a link.
 */
function createProof(proofFilePath: string): {
  proof: string;
  fileContent: string;
} {
  const proof = crypto.randomBytes(32);
  const content = JSON.stringify({
    sha256: crypto.createHash("sha256").update(proof).digest("hex"),
    expiresAt: Date.now() + PROOF_LIFETIME_MS,
  });

  let isCreated = false;

  try {
    // Removes a stale file. For a symbolic link, this removes the link only.
    fs.rmSync(proofFilePath, { force: true });

    const file = fs.openSync(proofFilePath, "wx", 0o600);

    isCreated = true;

    try {
      fs.writeSync(file, content);
    } finally {
      fs.closeSync(file);
    }
  } catch (error) {
    // Remove the file only when this run created it. When the open failed,
    // the entry at this path is not from this run.
    if (isCreated) removeProofFile(proofFilePath);

    const code = (error as NodeJS.ErrnoException).code ?? "unknown";

    throw new OperatorError(
      `${NO_LINK} Cannot create the proof file ${proofFilePath} (${code}).\n` +
        "Check that the directory exists and that this user can write to it.",
    );
  }

  return { proof: proof.toString("hex"), fileContent: content };
}

/**
 * Removes the proof file.
 *
 * When `ownContent` is given, the file is removed only while it still holds
 * that content. Another run of the command can have written its own proof to
 * the same path after the server read the proof of this run. That file is not
 * ours to remove.
 */
function removeProofFile(proofFilePath: string, ownContent?: string) {
  try {
    if (
      ownContent !== undefined &&
      fs.existsSync(proofFilePath) &&
      fs.readFileSync(proofFilePath, "utf8") !== ownContent
    ) {
      return;
    }

    fs.rmSync(proofFilePath, { force: true });
  } catch {
    // The file holds only a hash and it expires in 60 seconds.
    console.error(`Cannot remove ${proofFilePath}. Remove it by hand.`);
  }
}

function toRecoveryResponse(
  status: number,
  body: string,
  expectedOrigin: string | null,
): RecoveryResponse {
  let parsed: unknown;

  try {
    parsed = JSON.parse(body);
  } catch {
    parsed = null;
  }

  const envelope = isRecord(parsed) ? parsed : {};
  const meta = isRecord(envelope.responseMeta) ? envelope.responseMeta : {};
  const error = isRecord(meta.error) ? meta.error : {};
  const data = isRecord(envelope.data) ? envelope.data : {};
  // Accept only the shape of an Appsmith error code. Other text could be
  // anything from the response body.
  const errorCode =
    typeof error.code === "string" && /^AE-[A-Z]{2,8}-\d{4}$/.test(error.code)
      ? error.code
      : "";
  const serverReportedSuccess = status === 200 && meta.success === true;
  const safeLink = serverReportedSuccess
    ? toSafeLink(data.link, expectedOrigin)
    : null;

  return {
    status,
    serverReportedSuccess,
    link: safeLink
      ? { link: safeLink, expiresAt: data.expiresAt, type: data.type }
      : null,
    errorCode,
  };
}

function parseHttpUrl(value: string): URL | null {
  try {
    const url = new URL(value);

    return ["http:", "https:"].includes(url.protocol) ? url : null;
  } catch {
    return null;
  }
}

/**
 * Returns the link in a form that is safe to print, or null to refuse it.
 *
 * - The link must be an `http` or `https` URL.
 * - It must hold no control character and no white space. A control character
 *   could change what the terminal shows.
 * - The link must have the origin `expectedOrigin`. See `getExpectedOrigin`.
 *   When `expectedOrigin` is null, the link is refused.
 *
 * The result is the normalised URL, not the text from the response.
 */
function toSafeLink(
  value: unknown,
  expectedOrigin: string | null,
): string | null {
  // eslint-disable-next-line no-control-regex
  if (typeof value !== "string" || /[\x00-\x1f\x7f-\x9f\s]/.test(value)) {
    return null;
  }

  const link = parseHttpUrl(value);

  if (!link || !expectedOrigin || expectedOrigin !== link.origin) return null;

  return link.href;
}

/**
 * Returns the origin that a link must have, or null when there is none.
 *
 * - When the operator entered an address in this run, it is that origin. The
 *   server builds the link from it.
 * - Otherwise it is the origin of `APPSMITH_BASE_URL`. index.ts loads this
 *   value from the env file that the server also reads.
 * - It is null when `APPSMITH_BASE_URL` is not set or is not an `http` or
 *   `https` URL, because the server then issues no link without an entered
 *   address.
 */
function getExpectedOrigin(enteredOrigin: string | null): string | null {
  return (
    enteredOrigin ??
    parseHttpUrl(process.env.APPSMITH_BASE_URL ?? "")?.origin ??
    null
  );
}

/**
 * Returns the origin of the address that the operator entered, or null when
 * the address is not valid. The server applies the same rule to `baseUrl`.
 *
 * - White space at the ends is removed. One `/` at the end is accepted.
 * - The address must be an `http` or `https` URL with a host. A port is
 *   optional. Port 0 is not valid: the server accepts ports 1 to 65535.
 * - It must hold no path, query, fragment, user name or password.
 * - It must hold no control character and no white space.
 */
function toEnteredOrigin(answer: string): string | null {
  const address = answer.trim();

  if (
    // eslint-disable-next-line no-control-regex
    /[\x00-\x1f\x7f-\x9f\s]/.test(address) ||
    // The URL parser reads `\` as `/` and drops an empty query or fragment.
    // Check the text itself, so that the parser cannot hide a part.
    !/^https?:\/\/[^/\\?#@]+\/?$/i.test(address)
  ) {
    return null;
  }

  const url = parseHttpUrl(address);

  if (
    !url ||
    !url.hostname ||
    url.port === "0" ||
    url.username ||
    url.password ||
    url.pathname !== "/" ||
    url.search ||
    url.hash
  ) {
    return null;
  }

  return url.origin;
}

/**
 * Sends the request to the backend. The whole exchange, with the response
 * body, has `REQUEST_TIMEOUT_MS`.
 *
 * - Rejects with `AnswerNotReceived` when the server does not answer in time,
 *   or when the response starts and then breaks off.
 * - Rejects with `AnswerNotReceived` and stops the request when `promptClosed`
 *   aborts before the answer is complete. An answer that arrives later is dropped.
 * - Rejects without a message when the request fails before any response, for
 *   example when the server refuses the connection.
 *
 * The request uses its own agent, so no proxy setting can send it elsewhere.
 * It carries no forwarding headers: the server must see a direct local call.
 *
 * `expectedOrigin` is the origin that the link in the response must have.
 */
async function postRecoveryRequest(
  payload: {
    email: string;
    proof: string;
    allowSsoLocalPassword: boolean;
    baseUrl?: string;
  },
  expectedOrigin: string | null,
  promptClosed: AbortSignal,
): Promise<RecoveryResponse> {
  const body = JSON.stringify(payload);

  return new Promise<RecoveryResponse>((resolve, reject) => {
    const request = http.request(getRecoveryUrl(), {
      method: "POST",
      agent: new http.Agent(),
      timeout: REQUEST_TIMEOUT_MS,
      headers: {
        "Content-Type": "application/json",
        "Content-Length": Buffer.byteLength(body),
      },
    });

    // The `timeout` option counts idle time only and restarts on each chunk.
    // This deadline limits the whole exchange.
    let timedOut = false;
    const stopOnTimeout = () => {
      timedOut = true;
      request.destroy(new Error("Timeout"));
    };
    const deadline = setTimeout(stopOnTimeout, REQUEST_TIMEOUT_MS);

    // The request may have reached the server, so the text does not say that
    // no link was generated. A promise settles once, so `fail` and a late
    // answer change nothing after this.
    const stopOnPromptClosed = () => {
      reject(new AnswerNotReceived(PROMPT_CLOSED_AFTER_REQUEST));
      request.destroy();
    };

    promptClosed.addEventListener("abort", stopOnPromptClosed);

    request.on("close", () => {
      clearTimeout(deadline);
      promptClosed.removeEventListener("abort", stopOnPromptClosed);
    });

    // Once the connection is made, the request may have reached the server.
    // Before that, for example when the connection is refused, it has not.
    let connected = false;

    request.on("socket", (socket) => {
      if (socket.connecting) socket.once("connect", () => (connected = true));
      else connected = true;
    });

    // Do not pass the cause on. A caller could print it.
    const fail = () => {
      if (timedOut) reject(new AnswerNotReceived(SERVER_TIMED_OUT));
      else if (connected) {
        reject(new AnswerNotReceived(RESPONSE_INTERRUPTED));
      } else reject(new Error("Request failed"));
    };

    request.on("timeout", stopOnTimeout);
    request.on("error", fail);
    request.on("response", (response) => {
      const chunks: Buffer[] = [];
      let size = 0;

      response.on("data", (chunk: Buffer) => {
        size += chunk.length;

        if (size <= MAX_RESPONSE_BYTES) chunks.push(chunk);
      });
      response.on("error", fail);
      response.on("end", () => {
        resolve(
          toRecoveryResponse(
            response.statusCode ?? 0,
            size <= MAX_RESPONSE_BYTES ? Buffer.concat(chunks).toString() : "",
            expectedOrigin,
          ),
        );
      });
    });
    request.end(body);
  });
}

/**
 * Creates a new proof, sends one request and removes the proof file.
 *
 * `enteredOrigin` is the origin of the address that the operator entered, or
 * null. When it is set, the request carries it as `baseUrl`.
 *
 * `promptClosed` aborts when the operator closes the prompt.
 *
 * - When it aborted before this call, no request is sent.
 * - When it aborts while the request is pending, the request stops and the
 *   message says that the server may have generated a link.
 */
async function requestLink(
  email: string,
  allowSsoLocalPassword: boolean,
  enteredOrigin: string | null,
  promptClosed: AbortSignal,
): Promise<RecoveryResponse> {
  // Every earlier request of this run got an answer without a link.
  if (promptClosed.aborted) throw new OperatorError(PROMPT_CLOSED);

  const proofFilePath = getProofFilePath();
  const { fileContent, proof } = createProof(proofFilePath);

  try {
    return await postRecoveryRequest(
      {
        email,
        proof,
        allowSsoLocalPassword,
        ...(enteredOrigin ? { baseUrl: enteredOrigin } : {}),
      },
      getExpectedOrigin(enteredOrigin),
      promptClosed,
    );
  } catch (error) {
    throw new OperatorError(
      error instanceof AnswerNotReceived ? error.message : SERVER_NOT_RUNNING,
    );
  } finally {
    // The server deletes the file when it reads it. This covers the other
    // cases, for example when the server is down.
    removeProofFile(proofFilePath, fileContent);
  }
}

function printLink({ expiresAt, link, type }: RecoveryLink) {
  const expiry = new Date(
    typeof expiresAt === "string" || typeof expiresAt === "number"
      ? expiresAt
      : NaN,
  );

  console.log(
    [
      "",
      HEADING_BY_LINK_TYPE[String(type)] ?? "One-time link:",
      link,
      "",
      Number.isNaN(expiry.getTime())
        ? "The link expires 15 minutes after it was generated."
        : `The link expires at ${expiry.toISOString()} (UTC).`,
      "",
      "What to do next:",
      "- Give the link to the administrator through a safe channel.",
      "- The link works once. The administrator uses it to set a new password.",
      "- Using the link signs that account out everywhere.",
    ].join("\n"),
  );
}

async function recover(
  ask: (question: string) => Promise<string>,
  promptClosed: AbortSignal,
): Promise<void> {
  const email = (
    await ask("Email of the instance administrator to recover: ")
  ).trim();

  if (!email) throw new OperatorError(`No email was entered. ${NO_LINK}`);

  let allowSsoLocalPassword = false;
  let enteredOrigin: string | null = null;
  let response = await requestLink(email, false, null, promptClosed);

  if (response.errorCode === SSO_ACCOUNT_CODE) {
    console.log(
      [
        "",
        "This account signs in through single sign-on (SSO).",
        "If you continue, this administrator gets a local password.",
        "- The password works in addition to SSO.",
        "- It keeps working after the administrator signs in through SSO again.",
        "- It does not go through the identity provider's multi-factor check.",
        "- It stops working only when form login is turned off.",
      ].join("\n"),
    );

    if ((await ask("Type yes to continue: ")) !== "yes") {
      throw new OperatorError(`Stopped. ${NO_LINK}`);
    }

    allowSsoLocalPassword = true;
    response = await requestLink(email, true, null, promptClosed);
  }

  // The server makes this check last, after the single sign-on step.
  if (response.errorCode === BASE_URL_NOT_SET_CODE) {
    console.log(
      [
        "",
        "The base URL of this instance is not set (APPSMITH_BASE_URL).",
        "The link needs the address that people use to open Appsmith.",
      ].join("\n"),
    );

    enteredOrigin = toEnteredOrigin(
      await ask(
        "Address of this Appsmith instance, for example https://appsmith.example.com: ",
      ),
    );

    // Do not print the answer. It could hold a control character.
    if (!enteredOrigin) throw new OperatorError(ADDRESS_NOT_VALID);

    response = await requestLink(
      email,
      allowSsoLocalPassword,
      enteredOrigin,
      promptClosed,
    );
  }

  if (response.link) {
    printLink(response.link);

    if (enteredOrigin) {
      console.log(
        [
          "",
          "The link uses the address that you entered. Check that it is the address of this Appsmith instance.",
          "",
          "Set APPSMITH_BASE_URL to this address and restart Appsmith.",
          "Password reset emails and the recovery page in Admin settings need it.",
        ].join("\n"),
      );
    }

    return;
  }

  // Success without a usable link means that `toSafeLink` refused the link.
  // Never print that link.
  if (response.serverReportedSuccess) {
    throw new OperatorError(
      enteredOrigin
        ? LINK_NOT_SHOWN_FOR_ENTERED_ADDRESS
        : LINK_NOT_SHOWN_FOR_BASE_URL,
    );
  }

  throw new OperatorError(
    MESSAGE_BY_ERROR_CODE[response.errorCode] ??
      `${NO_LINK} The server answered with HTTP status ${response.status} and error code ${response.errorCode || "unknown"}.`,
  );
}

/**
 * Asks the running backend for a one-time link that lets one instance
 * administrator set a new password. Never reads or writes the database.
 * Returns the exit code: 0 when the link was printed, 1 otherwise.
 */
export async function run(args: string[]): Promise<number> {
  if (args.length > 0) {
    console.error(
      "appsmithctl recover-account takes no arguments. Run it again without arguments. It asks for the email.",
    );

    return 1;
  }

  if (!process.stdin.isTTY || !process.stdout.isTTY) {
    console.error(
      "appsmithctl recover-account must run in an interactive terminal, because it prints a one-time link.\n" +
        "Do not pipe or redirect it. With Docker, use `docker exec -it`.",
    );

    return 1;
  }

  const terminal = readline.createInterface({
    input: process.stdin,
    output: process.stdout,
  });

  // The operator can close the prompt at any time, for example with Ctrl+D.
  //
  // - A question never settles then. `promptClosed` rejects, so the command
  //   fails with a message.
  // - A pending request must stop. `closure` aborts, so `postRecoveryRequest`
  //   stops it.
  const closure = new AbortController();
  const promptClosed = new Promise<never>((_resolve, reject) => {
    terminal.once("close", () => {
      closure.abort();
      reject(new OperatorError(PROMPT_CLOSED));
    });
  });

  // The command also closes the prompt when it ends. No question and no
  // request is pending then, so the close changes nothing. Nothing waits for
  // the promise, so handle the rejection here.
  promptClosed.catch(() => {});

  try {
    await recover(
      async (question) =>
        Promise.race([promptClosed, terminal.question(question)]),
      closure.signal,
    );

    return 0;
  } catch (error) {
    // Print only the messages written in this file. Any other error could
    // hold a secret.
    console.error(
      error instanceof OperatorError
        ? error.message
        : `${NO_LINK} The command failed.`,
    );

    return 1;
  } finally {
    terminal.close();
  }
}
