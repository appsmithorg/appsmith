import { afterEach, beforeEach, describe, expect, test } from "@jest/globals";
import fs from "node:fs";
import fsPromises from "fs/promises";
import os from "node:os";
import path from "node:path";
import util from "node:util";

import * as Constants from "./constants";
import * as utils from "./utils";

describe("execCommandReturningOutput", () => {
  test("Output of echo", async () => {
    const result = await utils.execCommandReturningOutput([
      "echo",
      "hello",
      "world",
    ]);

    expect(result).toBe("hello world");
  });

  test("Node console out", async () => {
    const result = await utils.execCommandReturningOutput([
      "node",
      "--eval",
      "console.log('to out')",
    ]);

    expect(result).toBe("to out");
  });

  test("Node console err", async () => {
    const result = await utils.execCommandReturningOutput([
      "node",
      "--eval",
      "console.error('to err')",
    ]);

    expect(result).toBe("to err");
  });

  test("Node console out and err", async () => {
    const result = await utils.execCommandReturningOutput([
      "node",
      "--eval",
      "console.log('to out'); console.error('to err')",
    ]);

    expect(result).toBe("to out\nto err");
  });

  test("Node console err and out", async () => {
    const result = await utils.execCommandReturningOutput([
      "node",
      "--eval",
      "console.error('to err'); console.log('to out')",
    ]);

    expect(result).toBe("to out\nto err");
  });
});

describe("execCommandSilent", () => {
  test("Runs a command", async () => {
    await utils.execCommandSilent(["echo"]);
  });

  test("silences stdout and stderr", async () => {
    const consoleSpy = jest.spyOn(console, "log");

    await utils.execCommandSilent(["node", "--eval", "console.log('test')"]);
    expect(consoleSpy).not.toHaveBeenCalled();
    consoleSpy.mockRestore();
  });

  test("handles errors silently", async () => {
    await expect(
      utils.execCommandSilent(["nonexistentcommand"]),
    ).rejects.toThrow();
  });
});

describe("toRedisCliConnection", () => {
  test("splits a full redis URL into redis-cli flags and a password", () => {
    expect(
      utils.toRedisCliConnection("redis://appuser:s3cret@redis.example:6380"),
    ).toEqual({
      args: ["-h", "redis.example", "-p", "6380", "--user", "appuser"],
      password: "s3cret",
    });
  });

  test("adds --tls for a rediss URL and decodes the password", () => {
    expect(
      utils.toRedisCliConnection("rediss://:p%40ss%3Dword@redis.example"),
    ).toEqual({
      args: ["-h", "redis.example", "-p", "6379", "--tls"],
      password: "p@ss=word",
    });
  });

  test("treats the redis-cluster scheme like redis", () => {
    expect(
      utils.toRedisCliConnection(
        "redis-cluster://:secret@cluster.example:6379",
      ),
    ).toEqual({
      args: ["-h", "cluster.example", "-p", "6379"],
      password: "secret",
    });
  });

  test("accepts a bare host or host:port without a password", () => {
    expect(utils.toRedisCliConnection("redis.example")).toEqual({
      args: ["-h", "redis.example", "-p", "6379"],
      password: null,
    });
    expect(utils.toRedisCliConnection("redis.example:6380")).toEqual({
      args: ["-h", "redis.example", "-p", "6380"],
      password: null,
    });
  });

  test("returns null for empty or unset values", () => {
    expect(utils.toRedisCliConnection("")).toBeNull();
    expect(utils.toRedisCliConnection("   ")).toBeNull();
    expect(utils.toRedisCliConnection("undefined")).toBeNull();
    expect(utils.toRedisCliConnection(undefined)).toBeNull();
  });

  test("rejects an invalid URL without the password in the error", () => {
    let error: unknown;

    try {
      // An out-of-range APPSMITH_REDIS_PORT composes a URL like this one.
      utils.toRedisCliConnection("redis://:pw1@redis.example:99999");
    } catch (e) {
      error = e;
    }

    expect(error).toBeInstanceOf(Error);
    expect((error as Error).message).toBe(
      "APPSMITH_REDIS_URL is not a valid URL.",
    );
    expect(util.format(error)).not.toContain("pw1");
  });
});

describe("env file readers", () => {
  const originalRedisUrl = process.env.APPSMITH_REDIS_URL;
  const originalDbUrl = process.env.APPSMITH_DB_URL;
  const originalMongoUri = process.env.APPSMITH_MONGO_DB_URI;
  const originalTmp = process.env.TMP;
  const realReadFileSync = fs.readFileSync;
  let tmpDir: string;

  beforeEach(() => {
    delete process.env.APPSMITH_REDIS_URL;
    delete process.env.APPSMITH_DB_URL;
    delete process.env.APPSMITH_MONGO_DB_URI;
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "ctl-utils-test-"));
    process.env.TMP = tmpDir;
    jest
      .spyOn(fs, "readFileSync")
      .mockImplementation((file, options) =>
        file === Constants.ENV_PATH
          ? [
              "APPSMITH_DB_URL=mongodb://user:a%3Db@mongo.example:27017/appsmith?authSource=admin&tls=true",
              "APPSMITH_REDIS_URL=redis://:secret==@redis.example:6379",
            ].join("\n")
          : realReadFileSync(file, options),
      );
  });

  afterEach(() => {
    process.env.APPSMITH_REDIS_URL = originalRedisUrl;
    process.env.APPSMITH_DB_URL = originalDbUrl;
    process.env.APPSMITH_MONGO_DB_URI = originalMongoUri;

    if (originalTmp === undefined) delete process.env.TMP;
    else process.env.TMP = originalTmp;

    jest.restoreAllMocks();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  function writePreDefinedEnv(content: string) {
    fs.writeFileSync(path.join(tmpDir, "pre-define.json"), content);
  }

  test("readRedisUrlSetting reads the env file when pre-define.json does not exist, keeping '=' characters", () => {
    expect(utils.readRedisUrlSetting()).toBe(
      "redis://:secret==@redis.example:6379",
    );
  });

  test("getRedisCliConnection uses the URL the entrypoint composed from host, port and password", () => {
    // The CLI copies docker.env's local default into process.env at startup.
    process.env.APPSMITH_REDIS_URL = "redis://:generated@127.0.0.1:6379";
    writePreDefinedEnv(
      JSON.stringify({
        APPSMITH_REDIS_HOST: "redis.example.com",
        APPSMITH_REDIS_URL: "rediss://:p%40ss@redis.example.com:6380",
      }),
    );

    expect(utils.getRedisCliConnection()).toEqual({
      args: ["-h", "redis.example.com", "-p", "6380", "--tls"],
      password: "p@ss",
    });
  });

  test("readRedisUrlSetting uses the environment when pre-define.json has no Redis URL", () => {
    process.env.APPSMITH_REDIS_URL = "redis://:generated@127.0.0.1:6379";
    writePreDefinedEnv(JSON.stringify({ APPSMITH_CUSTOM_DOMAIN: "x.example" }));

    expect(utils.readRedisUrlSetting()).toBe(
      "redis://:generated@127.0.0.1:6379",
    );
  });

  test("readRedisUrlSetting ignores an empty Redis URL in pre-define.json", () => {
    process.env.APPSMITH_REDIS_URL = "redis://:generated@127.0.0.1:6379";
    writePreDefinedEnv(JSON.stringify({ APPSMITH_REDIS_URL: "" }));

    expect(utils.readRedisUrlSetting()).toBe(
      "redis://:generated@127.0.0.1:6379",
    );
  });

  test("readRedisUrlSetting ignores a whitespace or non-string Redis URL in pre-define.json", () => {
    process.env.APPSMITH_REDIS_URL = "redis://:generated@127.0.0.1:6379";

    for (const content of [
      JSON.stringify({ APPSMITH_REDIS_URL: "   " }),
      JSON.stringify({ APPSMITH_REDIS_URL: 6379 }),
      "null",
    ]) {
      writePreDefinedEnv(content);
      expect(utils.readRedisUrlSetting()).toBe(
        "redis://:generated@127.0.0.1:6379",
      );
    }
  });

  test("readRedisUrlSetting falls back and logs when pre-define.json cannot be read", () => {
    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});

    process.env.APPSMITH_REDIS_URL = "redis://:generated@127.0.0.1:6379";
    writePreDefinedEnv(
      JSON.stringify({
        APPSMITH_REDIS_URL: "redis://:p@redis.example.com:6379",
      }),
    );
    fs.chmodSync(path.join(tmpDir, "pre-define.json"), 0o000);

    try {
      fs.accessSync(path.join(tmpDir, "pre-define.json"), fs.constants.R_OK);

      return; // Running as root: the file stays readable, so this case cannot occur.
    } catch {
      // Unreadable, as expected.
    }

    expect(utils.readRedisUrlSetting()).toBe(
      "redis://:generated@127.0.0.1:6379",
    );
    expect(errorSpy).toHaveBeenCalledWith(
      expect.stringContaining("Cannot read"),
    );
  });

  test("readRedisUrlSetting falls back without logging the content of a malformed pre-define.json", () => {
    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});

    process.env.APPSMITH_REDIS_URL = "redis://:generated@127.0.0.1:6379";
    // V8's error for this input quotes the bad token, so logging the error would leak it.
    writePreDefinedEnv('{"APPSMITH_REDIS_URL": pw1}');

    expect(utils.readRedisUrlSetting()).toBe(
      "redis://:generated@127.0.0.1:6379",
    );
    expect(errorSpy).toHaveBeenCalled();

    for (const call of errorSpy.mock.calls) {
      expect(util.format(...call)).not.toContain("pw1");
    }
  });
});

describe("listLocalBackupFiles", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  test("lists backups oldest first, not in readdir order", async () => {
    jest
      .spyOn(fsPromises, "readdir")
      .mockResolvedValue([
        "appsmith-backup-2026-09-24T12-00-00.000Z.tar.gz",
        "appsmith-backup-2026-09-22T12-00-00.000Z.tar.gz.enc",
        "not-a-backup.txt",
        "appsmith-backup-2026-09-23T12-00-00.000Z.tar.gz",
      ] as never);

    expect(await utils.listLocalBackupFiles()).toEqual([
      "appsmith-backup-2026-09-22T12-00-00.000Z.tar.gz.enc",
      "appsmith-backup-2026-09-23T12-00-00.000Z.tar.gz",
      "appsmith-backup-2026-09-24T12-00-00.000Z.tar.gz",
    ]);
  });
});
