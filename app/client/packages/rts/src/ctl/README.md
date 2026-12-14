# `appsmithctl`

This is the source for the `appsmithctl` command in Appsmith containers.

The CLI reads `docker.env` with the same data-only parser as container startup.
Quoted values and complete database URLs, including query options, are preserved;
invalid files stop the command before dispatch. External environment values take
precedence, except for the Redis URL described below. `APPSMITH_MONGODB_URI` is supported as a fallback when
`APPSMITH_DB_URL` is unset. Restore resolves the target database URL once and uses
that value for both the database restore and the saved configuration.

Commands that talk to Redis use the same `APPSMITH_REDIS_URL` as the services.
They read it from `$TMP/pre-define.json` first, where the entrypoint stores the URL
it builds from `APPSMITH_REDIS_HOST`, `APPSMITH_REDIS_PORT` and
`APPSMITH_REDIS_PASSWORD`. A URL in that file also wins over one passed with
`docker exec -e`. When the file has no Redis URL, they use the environment and then
`docker.env`.

## `recover-account`

Use this command when no instance administrator can sign in. It asks the running
Appsmith server for a one-time link. The link lets one instance administrator set a
new password. The command never reads or writes the database.

```bash
# Docker
docker exec -it <container> appsmithctl recover-account

# Kubernetes
kubectl exec -it <pod> -c appsmith -- appsmithctl recover-account
```

Heroku is not supported. `heroku run` starts a separate dyno, so the command cannot
reach the running server.

How it works:

1. The command asks for the email of the instance administrator. It takes no
   arguments, so the email is never on the command line.
2. It writes a one-time proof to `$TMP/account-recovery-proof.json` (`/tmp/appsmith`
   when `TMP` is not set). Only the file's owner can read it. The server reads the
   file to confirm that the command ran inside the Appsmith container, then deletes it.
3. It calls the server on a loopback address, `http://127.0.0.1:8080` by default.
4. When `APPSMITH_BASE_URL` is not set, it asks for the address of the instance and
   calls the server again with that address.
5. It prints the link once.

What to know:

- The Appsmith server must be running. The command does not work without it.
- The server must listen on the loopback address. Check `APPSMITH_SERVER_ADDRESS`.
- Run it in an interactive terminal (`docker exec -it`). Inside the container, the
  command blocks piping and redirection, so the link does not end up in a file or a
  log.
- The command cannot see the host. Do not redirect, pipe or capture the output of
  the outer `docker exec -it` or `kubectl exec -it` command. That output holds the
  link.
- Turn off terminal recording before you run the command, for example a session
  recorder. The command cannot detect a recording, and a recording would keep the
  link.
- When you close the prompt, for example with Ctrl+D, the command stops and shows
  no link.
  - At a question, no link was generated.
  - After you answered, while the command waits for the server, the server may have
    generated a link all the same. That link then replaced the earlier link of the
    account. Run the command again to get a new link.
- The link expires after 15 minutes and works once. Using it signs that account out
  everywhere.
- Give the link to the administrator through a safe channel.
- When the account signs in through single sign-on (SSO), the command asks you to
  type `yes` first. Continuing gives the administrator a local password:
  - The password works in addition to SSO.
  - It keeps working after the administrator signs in through SSO again.
  - It does not go through the identity provider's multi-factor check.
  - It stops working only when form login is turned off.
- When form login is turned off, run `appsmithctl enable-form-login` first.
- The link starts with `APPSMITH_BASE_URL`. The command refuses a link that does
  not start with it. When the server has `APPSMITH_BASE_URL` and the command cannot
  read it, the command refuses every link.
- When `APPSMITH_BASE_URL` is not set, the command asks for the address that people
  use to open Appsmith, for example `https://appsmith.example.com`:
  - Enter the scheme (`http` or `https`) and the host. Add the port when there is
    one. Do not add a path, a query or a user name.
  - The link starts with the address that you enter. The command refuses a link
    that does not start with it.
  - When the address is not valid, the command stops and generates no link. Run it
    again.
  - Setting `APPSMITH_BASE_URL` is still recommended. Password reset emails and the
    recovery page in Admin settings need it.
- The command and the server must use the same `TMP` directory and run as the same
  user. `docker exec -u <another user>` does not work.
- The `TMP` directory must be a real directory, not a symbolic link. The server's
  user must own it, and no group or other user may write to it. A volume mounted
  there with group write access, for example through `fsGroup`, makes the server
  refuse every request. The server log names the check that failed.
- Run one command at a time. Each run replaces the proof of the run before it, so
  two runs at the same moment can fail.
- When the command reports that the server could not confirm that it ran inside the
  container, run it again. Each run makes a new proof.
