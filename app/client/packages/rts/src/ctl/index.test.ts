import { afterEach, beforeEach, describe, expect, test } from "@jest/globals";

describe("appsmithctl command dispatch", () => {
  const originalArgv = process.argv;
  const originalExitCode = process.exitCode;
  let run: jest.Mock;

  // Loads index.ts as the entry point for this command line. Other commands
  // and the env file reader are replaced, so nothing else runs.
  async function dispatch(...args: string[]) {
    process.argv = ["node", "appsmithctl", ...args];

    jest.isolateModules(() => {
      jest.doMock("./env-file", () => ({ readEnvFile: () => ({}) }));
      jest.doMock("./recover_account", () => ({ run }));

      for (const name of [
        "export_db",
        "import_db",
        "backup",
        "restore",
        "enable_form_login",
        "update_branding",
        "check_replica_set",
        "version",
        "mongo_shell_utils",
      ]) {
        // Virtual, because not every edition has every command.
        jest.doMock(`./${name}`, () => ({}), { virtual: true });
      }

      require("./index");
    });

    // Let the promise that run() returned settle.
    await new Promise((resolve) => setImmediate(resolve));
  }

  beforeEach(() => {
    run = jest.fn();
    jest.spyOn(console, "log").mockImplementation(() => {});
  });

  afterEach(() => {
    process.argv = originalArgv;
    process.exitCode = originalExitCode;
    jest.restoreAllMocks();
    jest.resetModules();
  });

  test.each(["recover-account", "ra"])(
    "%s reaches recover_account.run with the arguments after the command",
    async (command) => {
      run.mockResolvedValue(0);

      await dispatch(command, "extra", "arguments");

      expect(run).toHaveBeenCalledTimes(1);
      expect(run).toHaveBeenCalledWith(["extra", "arguments"]);
    },
  );

  test.each([0, 1])(
    "recover-account sets the exit code to %p, the result of run",
    async (exitCode) => {
      // Start from a value that neither case uses.
      process.exitCode = 7;
      run.mockResolvedValue(exitCode);

      await dispatch("recover-account");

      expect(run).toHaveBeenCalledWith([]);
      expect(process.exitCode).toBe(exitCode);
    },
  );

  test("another command does not reach recover_account.run", async () => {
    await dispatch("--help");

    expect(run).not.toHaveBeenCalled();
  });

  test("the help text lists recover-account right before enable-form-login", async () => {
    await dispatch("--help");

    const lines = (console.log as jest.Mock).mock.calls.map(String);
    const formLogin = lines.findIndex((line) =>
      line.includes("enable-form-login"),
    );

    expect(formLogin).toBeGreaterThan(0);
    expect(lines[formLogin - 1]).toContain("recover-account");
  });
});
