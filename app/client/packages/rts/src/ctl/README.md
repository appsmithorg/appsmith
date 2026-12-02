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
