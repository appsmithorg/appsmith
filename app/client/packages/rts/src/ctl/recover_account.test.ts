import { afterEach, beforeEach, describe, expect, test } from "@jest/globals";
import childProcess from "node:child_process";
import crypto from "node:crypto";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import fsPromises from "node:fs/promises";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import * as readline from "node:readline/promises";

import * as logger from "./logger";
import * as recover_account from "./recover_account";
import { showHelp } from "./utils";

jest.mock("node:readline/promises", () => ({ createInterface: jest.fn() }));

const EMAIL = "locked.out.admin@example.com";
const LINK =
  "https://appsmith.example.com/user/resetPassword?token=one-time-secret-token";
const EXPIRES_AT = "2030-01-31T10:15:30.000Z";
const PROOF_FILE_NAME = "account-recovery-proof.json";
const RECOVERY_PATH = "/internal/v1/account-recovery";
const NOT_ELIGIBLE_MESSAGE =
  "No link was generated. The email must belong to an instance administrator.";
const LINK_NOT_SHOWN =
  "The server reported that it generated a link, but this command does not show it.";
const EARLIER_LINK_REPLACED =
  "The earlier link of the account may have been replaced.";
const LINK_NOT_SHOWN_FOR_BASE_URL =
  LINK_NOT_SHOWN +
  "\nThis command shows a link only when it starts with `APPSMITH_BASE_URL`.\n" +
  EARLIER_LINK_REPLACED +
  "\nSet `APPSMITH_BASE_URL` to the same value for this command and for the server. Then run this command again to get a new link.";
const LINK_NOT_SHOWN_FOR_ENTERED_ADDRESS =
  LINK_NOT_SHOWN +
  "\nThis command shows a link only when it starts with the address that you entered.\n" +
  EARLIER_LINK_REPLACED +
  "\nRun this command again to get a new link. Enter the address that people use to open Appsmith.";

interface ReceivedRequest {
  method: string;
  url: string;
  headers: http.IncomingHttpHeaders;
  remoteAddress: string;
  body: string;
  /** The proof file as it was on disk when the request arrived. */
  proofFile: { content: string; mode: number; isSymbolicLink: boolean } | null;
}

interface PlannedResponse {
  status: number;
  /** The body, sent as JSON. */
  body?: unknown;
  /** The body, sent as it is. When set, `body` is not sent. */
  rawBody?: string;
  /** Send one small chunk every few milliseconds and never end the response. */
  neverEnds?: boolean;
  /** Send the start of the body, then close the connection. */
  breaksOff?: boolean;
  /** Read the request, then close the connection without any answer. */
  dropsBeforeAnswer?: boolean;
  /** Do what the real server does: delete the proof file before answering. */
  deleteProofFile?: boolean;
  /** Before answering, write this text to the proof path, as another run of the command would. */
  proofFileOfAnotherRun?: string;
  /** Hold the answer until the test calls `heldAnswer.release`. */
  held?: boolean;
}

function success(type = "RECOVERY"): PlannedResponse {
  return {
    status: 200,
    body: {
      responseMeta: { status: 200, success: true },
      data: { link: LINK, expiresAt: EXPIRES_AT, type },
    },
    deleteProofFile: true,
  };
}

function failure(
  status: number,
  code: string,
  message = "A server message that the command must not print",
): PlannedResponse {
  return {
    status,
    body: {
      responseMeta: { status, success: false, error: { code, message } },
    },
  };
}

describe("recover_account", () => {
  const originalTmp = process.env.TMP;
  const originalApiBaseUrl = process.env.APPSMITH_API_BASE_URL;
  const originalBaseUrl = process.env.APPSMITH_BASE_URL;
  const originalArgv = process.argv;
  const originalStdinIsTTY = process.stdin.isTTY;
  const originalStdoutIsTTY = process.stdout.isTTY;

  let tmpDir: string;
  let proofPath: string;
  let server: http.Server;
  let received: ReceivedRequest[];
  /** The chunks sent so far for a response that never ends. */
  let slowChunksSent: number;
  /** The state of the one response that has `held` set. */
  let heldAnswer: {
    /** Settles when the server got the request and holds its answer. */
    requestArrived: Promise<void>;
    /** Settles when the connection of that request closed. */
    connectionClosed: Promise<void>;
    /** Lets the server send the answer. */
    release: () => void;
  };
  let planned: PlannedResponse[];
  let answers: string[];
  let questions: string[];
  let stdout: string[];
  let stderr: string[];
  let spawnSpies: jest.SpyInstance[];
  let loggerSpies: jest.SpyInstance[];

  function setTTY(stdinIsTTY: boolean, stdoutIsTTY: boolean) {
    Object.defineProperty(process.stdin, "isTTY", {
      value: stdinIsTTY,
      configurable: true,
    });
    Object.defineProperty(process.stdout, "isTTY", {
      value: stdoutIsTTY,
      configurable: true,
    });
  }

  function readProofFile(): ReceivedRequest["proofFile"] {
    try {
      const stat = fs.lstatSync(proofPath);

      return {
        content: fs.readFileSync(proofPath, "utf8"),
        mode: stat.mode & 0o777,
        isSymbolicLink: stat.isSymbolicLink(),
      };
    } catch {
      return null;
    }
  }

  function allOutput(): string {
    return [...stdout, ...stderr].join("\n");
  }

  function sentProof(index: number): string {
    return JSON.parse(received[index].body).proof;
  }

  beforeEach(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "ctl-recover-test-"));
    proofPath = path.join(tmpDir, PROOF_FILE_NAME);
    process.env.TMP = tmpDir;
    process.env.APPSMITH_BASE_URL = "https://appsmith.example.com";
    received = [];
    slowChunksSent = 0;
    planned = [];
    answers = [EMAIL];
    questions = [];
    stdout = [];
    stderr = [];

    let onHeldRequestArrived: () => void;
    let onHeldConnectionClosed: () => void;
    let releaseHeldAnswer: () => void;
    const heldAnswerReleased = new Promise<void>((resolve) => {
      releaseHeldAnswer = resolve;
    });

    heldAnswer = {
      requestArrived: new Promise<void>((resolve) => {
        onHeldRequestArrived = resolve;
      }),
      connectionClosed: new Promise<void>((resolve) => {
        onHeldConnectionClosed = resolve;
      }),
      release: () => releaseHeldAnswer(),
    };

    server = http.createServer((req, res) => {
      const chunks: Buffer[] = [];

      req.on("data", (chunk) => chunks.push(chunk));
      req.on("end", async () => {
        received.push({
          method: req.method,
          url: req.url,
          headers: req.headers,
          remoteAddress: req.socket.remoteAddress,
          body: Buffer.concat(chunks).toString("utf8"),
          proofFile: readProofFile(),
        });

        const response = planned.shift() ?? failure(500, "AE-TEST-5000");

        if (response.proofFileOfAnotherRun !== undefined) {
          fs.writeFileSync(proofPath, response.proofFileOfAnotherRun);
        }

        if (response.dropsBeforeAnswer) {
          req.socket.destroy();

          return;
        }

        if (response.deleteProofFile) fs.rmSync(proofPath, { force: true });

        if (response.held) {
          res.on("close", onHeldConnectionClosed);
          onHeldRequestArrived();
          await heldAnswerReleased;
        }

        res.writeHead(response.status, { "Content-Type": "application/json" });

        if (response.neverEnds) {
          const slowChunks = setInterval(() => {
            slowChunksSent += 1;
            res.write(" ");
          }, 5);

          res.on("close", () => clearInterval(slowChunks));

          return;
        }

        if (response.breaksOff) {
          // The callback runs after the chunk was sent. So the command gets
          // the start of the response before the connection closes.
          res.write('{"responseMeta":', () => res.destroy());

          return;
        }

        res.end(response.rawBody ?? JSON.stringify(response.body));
      });
    });
    await new Promise<void>((resolve) =>
      server.listen(0, "127.0.0.1", resolve),
    );
    process.env.APPSMITH_API_BASE_URL = `http://127.0.0.1:${
      (server.address() as AddressInfo).port
    }/api/v1`;

    setTTY(true, true);
    (readline.createInterface as jest.Mock).mockImplementation(() => ({
      question: jest.fn(async (question: string) => {
        questions.push(question);

        if (answers.length === 0) throw new Error("Unexpected prompt");

        return answers.shift();
      }),
      once: jest.fn(),
      close: jest.fn(),
    }));

    jest.spyOn(console, "log").mockImplementation((...args) => {
      stdout.push(args.join(" "));
    });
    jest.spyOn(console, "error").mockImplementation((...args) => {
      stderr.push(args.join(" "));
    });
    jest.spyOn(console, "warn").mockImplementation((...args) => {
      stderr.push(args.join(" "));
    });

    spawnSpies = (
      [
        "spawn",
        "spawnSync",
        "exec",
        "execSync",
        "execFile",
        "execFileSync",
        "fork",
      ] as const
    ).map((name) => jest.spyOn(childProcess, name as "spawn"));
    loggerSpies = [
      jest.spyOn(logger, "backup_info").mockResolvedValue(),
      jest.spyOn(logger, "backup_error").mockResolvedValue(),
      jest.spyOn(fsPromises, "appendFile"),
      jest.spyOn(fs, "appendFileSync"),
    ];
  });

  afterEach(async () => {
    try {
      // Every test checks that the command started no process and logged nothing.
      for (const spy of [...spawnSpies, ...loggerSpies]) {
        expect(spy).not.toHaveBeenCalled();
      }

      // The email and the proofs are in no argument and no environment value.
      const argvAndEnv = [...process.argv, ...Object.values(process.env)].join(
        "\n",
      );

      received.forEach((_request, index) => {
        expect(argvAndEnv).not.toContain(sentProof(index));
      });

      expect(argvAndEnv).not.toContain(EMAIL);
    } finally {
      // Clean up also when a check above fails, so the next test starts clean.
      jest.restoreAllMocks();
      (readline.createInterface as jest.Mock).mockReset();
      process.argv = originalArgv;
      setTTY(originalStdinIsTTY, originalStdoutIsTTY);

      if (originalTmp === undefined) delete process.env.TMP;
      else process.env.TMP = originalTmp;

      if (originalApiBaseUrl === undefined) {
        delete process.env.APPSMITH_API_BASE_URL;
      } else process.env.APPSMITH_API_BASE_URL = originalApiBaseUrl;

      if (originalBaseUrl === undefined) delete process.env.APPSMITH_BASE_URL;
      else process.env.APPSMITH_BASE_URL = originalBaseUrl;

      await new Promise((resolve) => server.close(resolve));
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  test("is listed in the help text", () => {
    showHelp();

    expect(stdout.join("\n")).toContain("recover-account");
  });

  describe("refuses to start", () => {
    test.each([
      ["stdin is not a terminal", false, true],
      ["stdout is not a terminal", true, false],
    ])("when %s", async (_name, stdinIsTTY, stdoutIsTTY) => {
      setTTY(stdinIsTTY, stdoutIsTTY);

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain("interactive terminal");
      expect(readline.createInterface).not.toHaveBeenCalled();
      expect(received).toHaveLength(0);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("when an extra argument is given, and does not print it", async () => {
      const exitCode = await recover_account.run(["someone@example.com"]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain("takes no arguments");
      expect(allOutput()).not.toContain("someone@example.com");
      expect(readline.createInterface).not.toHaveBeenCalled();
      expect(received).toHaveLength(0);
    });

    test("when the prompt fails, without printing the error or the email", async () => {
      (readline.createInterface as jest.Mock).mockImplementation(() => ({
        question: jest.fn(async () => {
          throw new Error(`secret-prompt-error for ${EMAIL}`);
        }),
        once: jest.fn(),
        close: jest.fn(),
      }));

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr).toEqual(["No link was generated. The command failed."]);
      expect(stdout).toEqual([]);
      expect(received).toHaveLength(0);
    });

    test("when the email is empty", async () => {
      answers = ["   "];

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain("No email was entered");
      expect(received).toHaveLength(0);
      expect(fs.existsSync(proofPath)).toBe(false);
    });
  });

  describe("a closed prompt", () => {
    const PROMPT_CLOSED = "\nThe prompt was closed. No link was generated.";

    /**
     * A prompt that the operator closes at the question number `closeAt`, as
     * with Ctrl+D. That question never settles.
     */
    function closePromptAt(closeAt: number) {
      (readline.createInterface as jest.Mock).mockImplementation(() => {
        const terminal = new EventEmitter();

        return Object.assign(terminal, {
          question: jest.fn(async (question: string) => {
            questions.push(question);

            if (questions.length < closeAt) return answers.shift();

            process.nextTick(() => terminal.emit("close"));

            return new Promise<string>(() => {});
          }),
          close: jest.fn(),
        });
      });
    }

    test("at the email question: exits with code 1 and says that no link was generated", async () => {
      closePromptAt(1);

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(1);
      expect(stderr).toEqual([PROMPT_CLOSED]);
      expect(stdout).toEqual([]);
      expect(received).toHaveLength(0);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("at the single sign-on question: exits with code 1 and sends no second request", async () => {
      closePromptAt(2);
      planned = [failure(400, "AE-RCV-4008"), success()];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(1);
      expect(stderr).toEqual([PROMPT_CLOSED]);
      expect(received).toHaveLength(1);
      expect(allOutput()).not.toContain(LINK);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    describe("while a request is pending", () => {
      const PROMPT_CLOSED_AFTER_REQUEST =
        "The prompt was closed. The command shows no link.\n" +
        "The server may have generated a link all the same. If it did, that link replaced the earlier link of the account.\n" +
        "Run this command again to get a new link.";
      const NOT_IN_TIME = "not in time";

      let terminal: EventEmitter & { close: jest.Mock };

      /** Waits for `promise`, for 2 seconds of real time at most. */
      async function within<T>(
        promise: Promise<T>,
      ): Promise<T | typeof NOT_IN_TIME> {
        let timer: NodeJS.Timeout;

        try {
          return await Promise.race([
            promise,
            new Promise<typeof NOT_IN_TIME>((resolve) => {
              timer = setTimeout(() => resolve(NOT_IN_TIME), 2000);
            }),
          ]);
        } finally {
          clearTimeout(timer);
        }
      }

      /** A success that leaves the proof file for the command to remove. */
      function heldSuccess(): PlannedResponse {
        return { ...success(), deleteProofFile: false, held: true };
      }

      /**
       * Starts the command and closes the prompt while the server holds its
       * answer. Then lets the server send the answer and gives it time to
       * arrive. Returns the exit code, or `NOT_IN_TIME` when the command did
       * not end before the server answered.
       */
      async function closePromptDuringHeldRequest() {
        const finished = recover_account.run([]);

        try {
          expect(await within(heldAnswer.requestArrived)).toBeUndefined();
          expect(readProofFile()).not.toBeNull();

          terminal.emit("close");

          const exitCode = await within(finished);
          // The command stopped the request, so the connection closes
          // before the server answers.
          const connection = await within(heldAnswer.connectionClosed);
          const outputAtExit = allOutput();

          heldAnswer.release();
          // Give a late answer time to arrive. Nothing may print it.
          await new Promise((resolve) => setTimeout(resolve, 50));

          expect(connection).toBeUndefined();
          expect(allOutput()).toBe(outputAtExit);

          return exitCode;
        } finally {
          // Let the command end also when a check above fails.
          heldAnswer.release();
          await finished;
        }
      }

      beforeEach(() => {
        (readline.createInterface as jest.Mock).mockImplementation(() => {
          const emitter = new EventEmitter();

          terminal = Object.assign(emitter, {
            question: jest.fn(async (question: string) => {
              questions.push(question);

              return answers.shift();
            }),
            // The real interface emits `close` when the command closes it.
            close: jest.fn(() => emitter.emit("close")),
          });

          return terminal;
        });
      });

      test("the first request: exits with code 1, shows no link and says that the server may have generated one", async () => {
        planned = [heldSuccess()];

        const exitCode = await closePromptDuringHeldRequest();

        expect(exitCode).toBe(1);
        expect(stderr).toEqual([PROMPT_CLOSED_AFTER_REQUEST]);
        expect(stdout).toEqual([]);
        expect(received).toHaveLength(1);
        expect(fs.existsSync(proofPath)).toBe(false);
      });

      test("the request after the single sign-on confirmation: exits with code 1 and shows no link", async () => {
        answers = [EMAIL, "yes"];
        planned = [failure(400, "AE-RCV-4008"), heldSuccess()];

        const exitCode = await closePromptDuringHeldRequest();

        expect(exitCode).toBe(1);
        expect(stderr).toEqual([PROMPT_CLOSED_AFTER_REQUEST]);
        expect(received).toHaveLength(2);
        expect(JSON.parse(received[1].body).allowSsoLocalPassword).toBe(true);
        expect(allOutput()).not.toContain(LINK);
        expect(allOutput()).not.toContain("one-time-secret-token");
        expect(fs.existsSync(proofPath)).toBe(false);
      });

      test("no close by the operator: the command closes the prompt itself, exits with code 0 and prints the link once", async () => {
        planned = [success()];

        const exitCode = await recover_account.run([]);

        expect(exitCode).toBe(0);
        expect(terminal.close).toHaveBeenCalledTimes(1);
        expect(stderr).toEqual([]);
        expect(allOutput().split(LINK)).toHaveLength(2);
        expect(fs.existsSync(proofPath)).toBe(false);
      });
    });
  });

  describe("the proof file", () => {
    test("has mode 0600, the SHA-256 of the proof and a deadline 60 seconds ahead", async () => {
      // A wide umask must not widen the file mode.
      const originalUmask = process.umask(0);
      const before = Date.now();

      planned = [success()];

      try {
        await recover_account.run([]);
      } finally {
        process.umask(originalUmask);
      }

      const after = Date.now();
      const { proofFile } = received[0];
      const proof = sentProof(0);

      expect(proof).toMatch(/^[0-9a-f]{64}$/);
      expect(proofFile.mode).toBe(0o600);
      expect(proofFile.isSymbolicLink).toBe(false);
      expect(proofFile.content).not.toContain(proof);

      const parsed = JSON.parse(proofFile.content);

      expect(parsed.sha256).toBe(
        crypto
          .createHash("sha256")
          .update(Buffer.from(proof, "hex"))
          .digest("hex"),
      );
      expect(proofFile.content).toBe(
        `{"sha256":"${parsed.sha256}","expiresAt":${parsed.expiresAt}}`,
      );
      expect(parsed.expiresAt).toBeGreaterThanOrEqual(before + 60000);
      expect(parsed.expiresAt).toBeLessThanOrEqual(after + 60000);
    });

    test("replaces a stale file and does not write through a symbolic link", async () => {
      const target = path.join(tmpDir, "target-of-link");

      fs.writeFileSync(target, "untouched");
      fs.symlinkSync(target, proofPath);
      planned = [success()];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(0);
      expect(received[0].proofFile.isSymbolicLink).toBe(false);
      expect(received[0].proofFile.mode).toBe(0o600);
      expect(fs.readFileSync(target, "utf8")).toBe("untouched");
    });

    test("is removed after a failed request", async () => {
      planned = [failure(500, "AE-APP-5000")];

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(received[0].proofFile).not.toBeNull();
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("stops with a message when the file cannot be created", async () => {
      process.env.TMP = path.join(tmpDir, "missing-directory");

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain("Cannot create the proof file");
      expect(received).toHaveLength(0);
    });

    test("is removed when the command created it and the write then fails", async () => {
      jest.spyOn(fs, "writeSync").mockImplementationOnce(() => {
        throw Object.assign(new Error("secret-write-error"), {
          code: "ENOSPC",
        });
      });

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain(
        "Cannot create the proof file " + proofPath + " (ENOSPC).",
      );
      expect(allOutput()).not.toContain("secret-write-error");
      expect(fs.existsSync(proofPath)).toBe(false);
      expect(received).toHaveLength(0);
    });

    test("is not removed when another run wrote its own proof after the server read this one", async () => {
      planned = [
        {
          ...failure(400, "AE-RCV-4003"),
          proofFileOfAnotherRun: "the proof of another run",
        },
      ];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(1);
      expect(received).toHaveLength(1);
      expect(fs.readFileSync(proofPath, "utf8")).toBe(
        "the proof of another run",
      );
    });

    test("is not removed when another process created it first", async () => {
      // Another process creates the file after the command removed the stale one.
      jest.spyOn(fs, "openSync").mockImplementationOnce(() => {
        fs.writeFileSync(proofPath, "not from this run");

        throw Object.assign(new Error("file exists"), { code: "EEXIST" });
      });

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain(
        "Cannot create the proof file " + proofPath + " (EEXIST).",
      );
      expect(fs.readFileSync(proofPath, "utf8")).toBe("not from this run");
      expect(received).toHaveLength(0);
    });
  });

  describe("the request", () => {
    test("goes to loopback with the expected JSON body and no forwarding headers", async () => {
      answers = [`  ${EMAIL}  `];
      planned = [success()];

      await recover_account.run([]);

      expect(received).toHaveLength(1);

      const request = received[0];

      expect(request.method).toBe("POST");
      expect(request.url).toBe(RECOVERY_PATH);
      expect(request.remoteAddress).toBe("127.0.0.1");
      expect(request.headers["content-type"]).toBe("application/json");
      expect(JSON.parse(request.body)).toEqual({
        email: EMAIL,
        proof: expect.stringMatching(/^[0-9a-f]{64}$/),
        allowSsoLocalPassword: false,
      });

      for (const header in request.headers) {
        expect(header).not.toMatch(
          /^(x-forwarded-|forwarded$|x-real-ip$|via$)/,
        );
      }
    });

    test.each([
      [undefined, "http://127.0.0.1:8080"],
      ["", "http://127.0.0.1:8080"],
      ["http", "http://127.0.0.1:8080"],
      ["http://localhost:8080/api/v1", "http://127.0.0.1:8080"],
      ["http://localhost:9090/api/v1", "http://127.0.0.1:9090"],
      // No port means port 80, which is Caddy and not the backend.
      ["http://localhost/api/v1", "http://127.0.0.1:8080"],
      ["http://127.0.0.5:9090", "http://127.0.0.5:9090"],
      ["http://[::1]:9090/api/v1", "http://[::1]:9090"],
      ["http://user:pass@127.0.0.1:9090", "http://127.0.0.1:9090"],
      ["https://127.0.0.1:9090", "http://127.0.0.1:8080"],
      ["http://appsmith.example.com/api/v1", "http://127.0.0.1:8080"],
      ["http://127.0.0.1.example.com:9090", "http://127.0.0.1:8080"],
      ["http://10.0.0.7:8080/api/v1", "http://127.0.0.1:8080"],
    ])(
      "uses APPSMITH_API_BASE_URL %p only when it is a loopback address",
      (configured, expectedOrigin) => {
        if (configured === undefined) delete process.env.APPSMITH_API_BASE_URL;
        else process.env.APPSMITH_API_BASE_URL = configured;

        expect(recover_account.getRecoveryUrl().href).toBe(
          expectedOrigin + RECOVERY_PATH,
        );
      },
    );
  });

  describe("a successful request", () => {
    test("prints the link exactly once, with the expiry time and what to do", async () => {
      planned = [success()];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(0);
      expect(allOutput().split(LINK)).toHaveLength(2);
      expect(stdout.join("\n")).toContain(LINK);
      expect(stderr.join("\n")).not.toContain(LINK);
      expect(stdout.join("\n")).toContain(EXPIRES_AT);
      expect(stdout.join("\n")).toContain("safe channel");
      expect(stdout.join("\n")).toContain("works once");
      expect(stdout.join("\n")).toContain("signs that account out everywhere");
      expect(questions).toEqual([expect.stringContaining("Email")]);
      // The command asks for no address and gives no advice about the base URL.
      expect(allOutput()).not.toContain("APPSMITH_BASE_URL");
      // The server deleted the file. The cleanup must not fail on that.
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("prints the link in its normalised form", async () => {
      const response = success();

      (response.body as { data: { link: string } }).data.link =
        "HTTPS://Appsmith.Example.COM:443/user/resetPassword?token=abc";
      planned = [response];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(0);
      expect(stdout.join("\n")).toContain(
        "\nhttps://appsmith.example.com/user/resetPassword?token=abc\n",
      );
      expect(allOutput()).not.toContain("Appsmith.Example.COM");
    });

    test.each([
      ["ESC", "\u001b[2J"],
      ["BEL", "\u0007"],
      ["a line break", "\n"],
      ["DEL", "\u007f"],
    ])("treats a link that holds %s as a failure", async (_name, character) => {
      const response = success();

      (response.body as { data: { link: string } }).data.link =
        `https://appsmith.example.com/user/${character}resetPassword?token=abc`;
      planned = [response];

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stdout).toEqual([]);
      // The output is this text only, so it holds nothing from the link.
      expect(stderr).toEqual([LINK_NOT_SHOWN_FOR_BASE_URL]);
      expect(allOutput()).not.toContain("resetPassword");
    });

    test.each([
      ["the same origin", "https://appsmith.example.com", true],
      [
        "the same origin in another form",
        "HTTPS://APPSMITH.example.com:443/",
        true,
      ],
      ["another host", "https://other.example.com", false],
      ["another scheme", "http://appsmith.example.com", false],
      ["another port", "https://appsmith.example.com:8443", false],
      ["a value that is not a URL", "appsmith.example.com", false],
      ["an empty value", "", false],
      ["no value", undefined, false],
    ])(
      "checks the link against APPSMITH_BASE_URL: %s",
      async (_name, baseUrl, accepted) => {
        if (baseUrl === undefined) delete process.env.APPSMITH_BASE_URL;
        else process.env.APPSMITH_BASE_URL = baseUrl;

        planned = [success()];

        const exitCode = await recover_account.run([]);

        if (accepted) {
          expect(exitCode).toBe(0);
          expect(stdout.join("\n")).toContain(LINK);
        } else {
          expect(exitCode).toBe(1);
          // The server issued a link, so the text does not deny it.
          expect(stderr).toEqual([LINK_NOT_SHOWN_FOR_BASE_URL]);
          expect(stdout).toEqual([]);
          expect(allOutput()).not.toContain(LINK);
          expect(allOutput()).not.toContain("one-time-secret-token");
        }
      },
    );

    test("accepts a link only on HTTP 200", async () => {
      planned = [{ ...success(), status: 202 }];

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr).toEqual([
        "No link was generated. The server answered with HTTP status 202 and error code unknown.",
      ]);
      expect(allOutput()).not.toContain(LINK);
    });

    test.each([
      [
        "a 200 response that reports success without a link",
        { responseMeta: { success: true } },
      ],
      [
        "a link that is not an http or https URL",
        {
          responseMeta: { success: true },
          data: { link: "javascript:alert(1)", expiresAt: EXPIRES_AT },
        },
      ],
    ])(
      "treats %s as a failure, and does not say that no link was generated",
      async (_name, body) => {
        planned = [{ status: 200, body }];

        const exitCode = await recover_account.run([]);

        expect(exitCode).toBe(1);
        expect(stderr).toEqual([LINK_NOT_SHOWN_FOR_BASE_URL]);
        expect(stdout).toEqual([]);
        expect(allOutput()).not.toContain("javascript:");
      },
    );

    test.each([
      [
        "a body that is not JSON",
        { rawBody: "<html>not json secret-body-text</html>" },
      ],
      [
        "a body that reports no success",
        {
          body: {
            responseMeta: { success: false },
            data: { link: LINK, expiresAt: EXPIRES_AT },
          },
        },
      ],
    ])(
      "treats a 200 response with %s as a refusal",
      async (_name, response) => {
        planned = [{ status: 200, ...response }];

        const exitCode = await recover_account.run([]);

        expect(exitCode).toBe(1);
        expect(stderr).toEqual([
          "No link was generated. The server answered with HTTP status 200 and error code unknown.",
        ]);
        expect(stdout).toEqual([]);
        expect(allOutput()).not.toContain("secret-body-text");
        expect(allOutput()).not.toContain(LINK);
      },
    );
  });

  describe("a refused request", () => {
    test.each([
      ["AE-RCV-4003", NOT_ELIGIBLE_MESSAGE],
      ["AE-RCV-4004", "Run `appsmithctl enable-form-login` first"],
      [
        "AE-RCV-4007",
        "could not confirm that this command ran inside the Appsmith container",
      ],
      ["AE-RCV-4007", "same TMP directory and run as the same user"],
      [
        "AE-RCV-4007",
        "must be a real directory that only the server's user can write to",
      ],
      ["AE-APP-5000", "HTTP status 400 and error code AE-APP-5000"],
    ])("explains %s and exits non-zero", async (code, expected) => {
      const serverMessage = "server-message-" + code;

      planned = [failure(400, code, serverMessage)];

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain(expected);
      expect(stdout).toEqual([]);
      expect(allOutput()).not.toContain(serverMessage);
      expect(allOutput()).not.toContain(sentProof(0));
      expect(allOutput()).not.toContain(EMAIL);
      expect(received).toHaveLength(1);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("prints the same AE-RCV-4003 text whatever the server message says", async () => {
      const outputs: string[] = [];

      for (const message of [
        "No account has this email",
        "The account is not an instance administrator",
      ]) {
        stderr = [];
        answers = [EMAIL];
        planned = [failure(400, "AE-RCV-4003", message)];
        await recover_account.run([]);
        outputs.push(stderr.join("\n"));
      }

      expect(outputs[0]).toBe(NOT_ELIGIBLE_MESSAGE);
      expect(outputs[1]).toBe(NOT_ELIGIBLE_MESSAGE);
    });

    test("prints only a well-formed error code, never other text from the body", async () => {
      planned = [failure(418, "secret body text <script>")];

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain(
        "HTTP status 418 and error code unknown",
      );
      expect(allOutput()).not.toContain("secret body text");
    });
  });

  describe("an account that signs in through single sign-on (AE-RCV-4008)", () => {
    test("sends a second request with a new proof after the operator types yes", async () => {
      answers = [EMAIL, "yes"];
      planned = [failure(400, "AE-RCV-4008"), success("SSO_LOCAL_PASSWORD")];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(0);
      expect(questions[1]).toContain("yes");

      for (const sentence of [
        "This account signs in through single sign-on (SSO).",
        "The password works in addition to SSO.",
        "It keeps working after the administrator signs in through SSO again.",
        "It does not go through the identity provider's multi-factor check.",
        "It stops working only when form login is turned off.",
      ]) {
        expect(stdout.join("\n")).toContain(sentence);
      }

      expect(received).toHaveLength(2);
      expect(JSON.parse(received[0].body).allowSsoLocalPassword).toBe(false);
      expect(JSON.parse(received[1].body)).toEqual({
        email: EMAIL,
        proof: expect.stringMatching(/^[0-9a-f]{64}$/),
        allowSsoLocalPassword: true,
      });
      expect(sentProof(1)).not.toBe(sentProof(0));
      expect(JSON.parse(received[1].proofFile.content).sha256).not.toBe(
        JSON.parse(received[0].proofFile.content).sha256,
      );
      expect(received[1].proofFile.mode).toBe(0o600);
      expect(allOutput().split(LINK)).toHaveLength(2);
      expect(stdout.join("\n")).toContain("Link to set a local password:");
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test.each(["", "y", "YES", "yes please", "no"])(
      "sends no second request when the operator types %p",
      async (answer) => {
        answers = [EMAIL, answer];
        planned = [failure(400, "AE-RCV-4008"), success()];

        const exitCode = await recover_account.run([]);

        expect(exitCode).not.toBe(0);
        expect(received).toHaveLength(1);
        expect(allOutput()).not.toContain(LINK);
        expect(stderr.join("\n")).toContain("No link was generated");
        expect(fs.existsSync(proofPath)).toBe(false);
      },
    );

    test("does not ask twice when the second request is refused the same way", async () => {
      answers = [EMAIL, "yes"];
      planned = [failure(400, "AE-RCV-4008"), failure(400, "AE-RCV-4008")];

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(received).toHaveLength(2);
      expect(questions).toHaveLength(2);
    });
  });

  describe("an instance with no base URL (AE-RCV-4005)", () => {
    const ADDRESS = "https://appsmith.example.com";
    const SET_BASE_URL_ADVICE = "Set APPSMITH_BASE_URL to this address";

    beforeEach(() => {
      delete process.env.APPSMITH_BASE_URL;
    });

    test("asks for the address, then sends a second request with the address and a new proof", async () => {
      answers = [EMAIL, ADDRESS];
      planned = [failure(400, "AE-RCV-4005"), success()];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(0);
      expect(questions).toHaveLength(2);
      expect(questions[1]).toBe(
        "Address of this Appsmith instance, for example https://appsmith.example.com: ",
      );

      for (const sentence of [
        "The base URL of this instance is not set (APPSMITH_BASE_URL).",
        "The link needs the address that people use to open Appsmith.",
      ]) {
        expect(stdout.join("\n")).toContain(sentence);
      }

      expect(received).toHaveLength(2);
      expect(JSON.parse(received[0].body)).toEqual({
        email: EMAIL,
        proof: expect.stringMatching(/^[0-9a-f]{64}$/),
        allowSsoLocalPassword: false,
      });
      expect(JSON.parse(received[1].body)).toEqual({
        email: EMAIL,
        proof: expect.stringMatching(/^[0-9a-f]{64}$/),
        allowSsoLocalPassword: false,
        baseUrl: ADDRESS,
      });
      expect(sentProof(1)).not.toBe(sentProof(0));
      expect(JSON.parse(received[1].proofFile.content).sha256).not.toBe(
        JSON.parse(received[0].proofFile.content).sha256,
      );
      expect(received[1].proofFile.mode).toBe(0o600);
      expect(allOutput().split(LINK)).toHaveLength(2);
      expect(stdout.join("\n")).toContain(LINK);
      expect(stdout.join("\n")).toContain(SET_BASE_URL_ADVICE);
      expect(stdout.join("\n")).toContain(
        "Password reset emails and the recovery page in Admin settings need it.",
      );
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test.each([
      ["with spaces at the ends", `  ${ADDRESS}  `, ADDRESS],
      ["with one slash at the end", `${ADDRESS}/`, ADDRESS],
      ["in another form", "HTTPS://Appsmith.Example.COM:443/", ADDRESS],
      [
        "with a port",
        "https://appsmith.example.com:8443",
        "https://appsmith.example.com:8443",
      ],
      ["with http", "http://10.0.0.7:8080", "http://10.0.0.7:8080"],
      [
        "with a dot at the end of the host",
        "https://appsmith.example.com.",
        "https://appsmith.example.com.",
      ],
    ])(
      "sends the address as a normalised origin: %s",
      async (_name, answer, expectedBaseUrl) => {
        answers = [EMAIL, answer];
        planned = [failure(400, "AE-RCV-4005"), failure(500, "AE-APP-5000")];

        await recover_account.run([]);

        expect(received).toHaveLength(2);
        expect(JSON.parse(received[1].body).baseUrl).toBe(expectedBaseUrl);
      },
    );

    test("sends the address in a third request after the single sign-on confirmation", async () => {
      answers = [EMAIL, "yes", ADDRESS];
      planned = [
        failure(400, "AE-RCV-4008"),
        failure(400, "AE-RCV-4005"),
        success("SSO_LOCAL_PASSWORD"),
      ];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(0);
      expect(questions).toHaveLength(3);
      expect(received).toHaveLength(3);
      expect(JSON.parse(received[1].body)).toEqual({
        email: EMAIL,
        proof: expect.stringMatching(/^[0-9a-f]{64}$/),
        allowSsoLocalPassword: true,
      });
      expect(JSON.parse(received[2].body)).toEqual({
        email: EMAIL,
        proof: expect.stringMatching(/^[0-9a-f]{64}$/),
        allowSsoLocalPassword: true,
        baseUrl: ADDRESS,
      });
      expect(new Set([sentProof(0), sentProof(1), sentProof(2)]).size).toBe(3);
      expect(allOutput().split(LINK)).toHaveLength(2);
      expect(stdout.join("\n")).toContain("Link to set a local password:");
      expect(stdout.join("\n")).toContain(SET_BASE_URL_ADVICE);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test.each([
      ["empty", ""],
      ["not a URL", "appsmith.example.com"],
      ["an ftp URL", "ftp://appsmith.example.com"],
      ["a javascript URL", "javascript:alert(1)"],
      ["a URL with a path", "https://appsmith.example.com/app"],
      ["a URL with two slashes at the end", "https://appsmith.example.com//"],
      ["a URL with a query", "https://appsmith.example.com/?next=1"],
      ["a URL with an empty query", "https://appsmith.example.com?"],
      ["a URL with a fragment", "https://appsmith.example.com/#top"],
      ["a URL with a user name", "https://admin@appsmith.example.com"],
      ["a URL with a password", "https://admin:pass@appsmith.example.com"],
      ["a URL with a backslash", "https://appsmith.example.com\\app"],
      ["a URL with no host", "https://"],
      ["a URL with port 0", "https://appsmith.example.com:0"],
      ["a URL with a space inside", "https://appsmith .example.com"],
      [
        "a URL with a control character",
        "https://appsmith.example.com\u001b[2J",
      ],
    ])(
      "sends no second request when the address is %s",
      async (_name, answer) => {
        answers = [EMAIL, answer];
        planned = [failure(400, "AE-RCV-4005"), success()];

        const exitCode = await recover_account.run([]);

        expect(exitCode).toBe(1);
        expect(received).toHaveLength(1);
        expect(questions).toHaveLength(2);
        expect(stderr.join("\n")).toContain(
          "No link was generated. The address is not valid.",
        );
        expect(stderr.join("\n")).toContain(
          "For example: https://appsmith.example.com",
        );
        expect(allOutput()).not.toContain(LINK);
        expect(allOutput()).not.toContain("one-time-secret-token");
        expect(allOutput()).not.toContain("\u001b");
        expect(allOutput()).not.toContain(SET_BASE_URL_ADVICE);
        expect(fs.existsSync(proofPath)).toBe(false);
      },
    );

    test.each([
      ["APPSMITH_BASE_URL is not set", undefined],
      // The entered address replaces APPSMITH_BASE_URL for this check.
      ["APPSMITH_BASE_URL has the origin of the link", ADDRESS],
    ])(
      "does not print a link on another origin than the entered address, when %s",
      async (_name, baseUrl) => {
        if (baseUrl !== undefined) process.env.APPSMITH_BASE_URL = baseUrl;

        answers = [EMAIL, "https://other.example.com"];
        planned = [failure(400, "AE-RCV-4005"), success()];

        const exitCode = await recover_account.run([]);

        expect(exitCode).toBe(1);
        expect(received).toHaveLength(2);
        expect(JSON.parse(received[1].body).baseUrl).toBe(
          "https://other.example.com",
        );
        expect(stderr).toEqual([LINK_NOT_SHOWN_FOR_ENTERED_ADDRESS]);
        expect(allOutput()).not.toContain(LINK);
        expect(allOutput()).not.toContain("one-time-secret-token");
        expect(allOutput()).not.toContain(SET_BASE_URL_ADVICE);
      },
    );

    test("asks for the address once only when the second request is refused the same way", async () => {
      const serverMessage = "server-message-AE-RCV-4005";

      answers = [EMAIL, ADDRESS];
      planned = [
        failure(400, "AE-RCV-4005", serverMessage),
        failure(400, "AE-RCV-4005", serverMessage),
        success(),
      ];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(1);
      expect(received).toHaveLength(2);
      expect(questions).toHaveLength(2);
      expect(stderr.join("\n")).toContain(
        "the server did not accept the address that you entered",
      );
      expect(stderr.join("\n")).toContain(
        "Set APPSMITH_BASE_URL and restart Appsmith",
      );
      expect(allOutput()).not.toContain(serverMessage);
      expect(allOutput()).not.toContain(LINK);
      expect(fs.existsSync(proofPath)).toBe(false);
    });
  });

  describe("a server that cannot be reached", () => {
    const NOT_RUNNING = "The Appsmith server is not running or not ready";
    const TIMED_OUT = "The server did not answer in time";

    test("connection refused: says so, exits non-zero and removes the proof file", async () => {
      // Close the server so that its port refuses connections.
      await new Promise((resolve) => server.close(resolve));

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain(NOT_RUNNING);
      expect(stderr.join("\n")).toContain(
        "The server must listen on the loopback address. Check `APPSMITH_SERVER_ADDRESS`.",
      );
      expect(stdout).toEqual([]);
      expect(fs.existsSync(proofPath)).toBe(false);
      expect(allOutput()).not.toContain(EMAIL);

      // afterEach closes the server again. Give it one to close.
      server = http.createServer();
      await new Promise<void>((resolve) =>
        server.listen(0, "127.0.0.1", resolve),
      );
    });

    test("a request error: prints nothing from the error or its cause", async () => {
      jest.spyOn(http, "request").mockImplementation((() => {
        const request = new EventEmitter() as http.ClientRequest;

        request.end = (() => {
          process.nextTick(() =>
            request.emit(
              "error",
              Object.assign(new Error("secret-error-text"), {
                cause: new Error("secret-cause-text"),
              }),
            ),
          );
          // A real request emits `close` after `error`.
          process.nextTick(() => request.emit("close"));

          return request;
        }) as http.ClientRequest["end"];

        return request;
      }) as unknown as typeof http.request);

      const exitCode = await recover_account.run([]);

      expect(exitCode).not.toBe(0);
      expect(stderr.join("\n")).toContain(NOT_RUNNING);
      expect(allOutput()).not.toContain("secret-error-text");
      expect(allOutput()).not.toContain("secret-cause-text");
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("a connection that closes before any answer: says that the server may have generated a link", async () => {
      planned = [{ status: 200, dropsBeforeAnswer: true }];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(1);
      // The request reached the server, so the server may have saved a link.
      expect(received).toHaveLength(1);
      expect(stderr).toEqual([
        "The command did not get a link. The connection to the server closed before the answer was complete.\n" +
          "The server may have generated a link all the same. If it did, that link replaced the earlier link of the account.\n" +
          "Run this command again to get a new link.",
      ]);
      expect(stdout).toEqual([]);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("a response that starts and then breaks off: says that the server may have generated a link", async () => {
      planned = [{ status: 200, breaksOff: true }];

      const exitCode = await recover_account.run([]);

      expect(exitCode).toBe(1);
      expect(received).toHaveLength(1);
      // The server answered, so it runs and it may have saved a link.
      expect(stderr).toEqual([
        "The command did not get a link. The connection to the server closed before the answer was complete.\n" +
          "The server may have generated a link all the same. If it did, that link replaced the earlier link of the account.\n" +
          "Run this command again to get a new link.",
      ]);
      expect(stdout).toEqual([]);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    test("timeout: sets a 10 second limit, says so and removes the proof file", async () => {
      let options: http.RequestOptions;
      let body = "";
      let proofFileDuringRequest: ReceivedRequest["proofFile"] = null;

      jest.spyOn(http, "request").mockImplementation(((
        _url: URL,
        requestOptions: http.RequestOptions,
      ) => {
        const request = new EventEmitter() as http.ClientRequest;

        options = requestOptions;
        request.destroy = ((error?: Error) => {
          process.nextTick(() => request.emit("error", error));
          process.nextTick(() => request.emit("close"));

          return request;
        }) as http.ClientRequest["destroy"];
        request.end = ((chunk: string) => {
          body = chunk;
          proofFileDuringRequest = readProofFile();
          // The server never answers.
          process.nextTick(() => request.emit("timeout"));

          return request;
        }) as http.ClientRequest["end"];

        return request;
      }) as unknown as typeof http.request);

      const exitCode = await recover_account.run([]);

      expect(options.timeout).toBe(10000);
      expect(proofFileDuringRequest).not.toBeNull();
      expect(exitCode).not.toBe(0);
      // The server may have generated a link, so the text does not deny it.
      expect(stderr.join("\n")).toContain(TIMED_OUT);
      expect(stderr.join("\n")).not.toContain("No link was generated");
      expect(allOutput()).not.toContain(JSON.parse(body).proof);
      expect(fs.existsSync(proofPath)).toBe(false);
    });

    describe("the 10 second limit for the whole exchange", () => {
      const nextTurn = async () =>
        new Promise<void>((resolve) => setImmediate(resolve));

      beforeEach(() => {
        // Only the command's own timer is fake. The HTTP client, the fake
        // server and the socket timeout keep real time.
        jest.useFakeTimers({
          doNotFake: [
            "Date",
            "hrtime",
            "nextTick",
            "performance",
            "queueMicrotask",
            "setImmediate",
            "clearImmediate",
            "setInterval",
            "clearInterval",
          ],
        });
      });

      afterEach(() => {
        jest.useRealTimers();
        // A response that never ends keeps its connection open.
        server.closeAllConnections();
      });

      test("stops a response that sends small chunks and never ends", async () => {
        planned = [{ status: 200, neverEnds: true }];

        let exitCode: number | undefined;
        const finished = recover_account.run([]).then((code) => {
          exitCode = code;
        });

        // Waits until that many more chunks were sent. Stops when the command
        // ends, or after 5 seconds of real time, so a failure cannot hang the
        // test. `Date` is not faked here.
        const waitForChunks = async (more: number) => {
          const target = slowChunksSent + more;
          const giveUpAt = Date.now() + 5000;

          while (
            exitCode === undefined &&
            slowChunksSent < target &&
            Date.now() < giveUpAt
          ) {
            await nextTurn();
          }
        };

        // Each chunk restarts the socket timeout, so only the limit can stop this.
        await waitForChunks(3);
        expect(slowChunksSent).toBeGreaterThanOrEqual(3);

        jest.advanceTimersByTime(9999);
        await waitForChunks(3);

        expect(exitCode).toBeUndefined();

        jest.advanceTimersByTime(1);

        // Give the command time to stop. Without the limit it never does.
        await waitForChunks(40);

        expect(exitCode).toBe(1);
        await finished;
        expect(stderr.join("\n")).toContain(TIMED_OUT);
        expect(stderr.join("\n")).not.toContain("No link was generated");
        expect(stdout).toEqual([]);
        expect(fs.existsSync(proofPath)).toBe(false);
      });

      test("is cleared when the request closes", async () => {
        planned = [success()];

        const exitCode = await recover_account.run([]);

        // The request closes a moment after the response ends.
        for (let turn = 0; turn < 20 && jest.getTimerCount() > 0; turn++) {
          await nextTurn();
        }

        expect(exitCode).toBe(0);
        expect(jest.getTimerCount()).toBe(0);
      });
    });
  });
});
