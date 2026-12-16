# A public request to /internal/* never reaches the backend. Caddy answers 404.
# The backend serves /internal/* only to callers inside the container.
POST http://localhost/internal/v1/account-recovery
Content-Type: application/json
{}
HTTP 404
[Asserts]
header "Server" not exists
body not contains "Scheme ="

GET http://127.0.0.1/internal/v1/account-recovery
HTTP 404
[Asserts]
body not contains "Scheme ="

GET http://local.com/internal/v1/any/other/path
HTTP 404
[Asserts]
body not contains "Scheme ="

GET http://local.com/internal/
HTTP 404

# Caddy ignores case in a path.
GET http://local.com/INTERNAL/v1/account-recovery
HTTP 404

# Caddy merges slashes and resolves dot segments before it picks a route.
GET http://local.com//internal/v1/account-recovery
HTTP 404

GET http://local.com/api/../internal/v1/account-recovery
[Options]
path-as-is: true
HTTP 404
[Asserts]
body not contains "Scheme ="

GET http://local.com/api/%2e%2e/internal/v1/account-recovery
[Options]
path-as-is: true
HTTP 404
[Asserts]
body not contains "Scheme ="

GET http://local.com/api/..%2finternal/v1/account-recovery
[Options]
path-as-is: true
HTTP 404
[Asserts]
body not contains "Scheme ="
