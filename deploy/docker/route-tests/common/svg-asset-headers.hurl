# A plain == on a header means exactly one value: hurl returns a list when
# the response has several, and a list never equals a string.

GET http://localhost/api/v1/assets/svg
HTTP 200
[Asserts]
header "Content-Security-Policy" count == 2
header "Content-Security-Policy" contains "sandbox; default-src 'none'; style-src 'unsafe-inline'"
header "Content-Security-Policy" contains "frame-ancestors {{frame_ancestors}}"
header "X-Content-Type-Options" == "nosniff"
header "Content-Disposition" == "attachment; filename=\"logo.svg\""

GET http://localhost/api/v1/other
HTTP 200
[Asserts]
header "Content-Security-Policy" == "frame-ancestors {{frame_ancestors}}"

GET http://localhost/api/v1/users/photo/abc
HTTP 200
[Asserts]
header "Content-Security-Policy" count == 2
header "Content-Security-Policy" contains "sandbox; default-src 'none'; style-src 'unsafe-inline'"
header "Content-Security-Policy" contains "frame-ancestors {{frame_ancestors}}"

GET http://localhost/auth/realms/appsmith/account
HTTP 200
[Asserts]
header "Content-Security-Policy" == "frame-ancestors {{frame_ancestors}}"
