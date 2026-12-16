# These requests carry a `token` query value in the URL, in the Referer header, and in
# headers that a proxy in front of Appsmith can add.
# entrypoint.sh then reads the access log. It fails when a value that starts with
# "route-test-secret-" is in the log, and when the requests are not in the log at all.
GET http://local.com/user/resetPassword?token=route-test-secret-page
Referer: http://local.com/user/resetPassword?token=route-test-secret-referer
HTTP 200

GET http://local.com/api/v1/users/verifyPasswordResetToken?token=route-test-secret-api&other=kept-in-uri
Referer: http://local.com/user/resetPassword?token=route-test-secret-referer&other=kept
HTTP 200

# The value is hidden wherever `token` sits in the query.
GET http://local.com/user/verify?email=someone%40example.com&token=route-test-secret-last&redirectUrl=%2Fapplications
HTTP 200

# The value is hidden when the key is percent-encoded, repeated, or after a `;`.
GET http://local.com/user/resetPassword?%74oken=route-test-secret-encoded-key
HTTP 200

GET http://local.com/user/resetPassword?token=route-test-secret-first&token=route-test-secret-second
HTTP 200

# The key can also be percent-encoded in a header that holds a URL.
GET http://local.com/user/resetPassword
Referer: http://local.com/user/resetPassword?%74oken=route-test-secret-referer-encoded-key
X-Original-URL: /user/resetPassword?a=1&%74%6F%6b%65%6E=route-test-secret-original-url-encoded-key
HTTP 200

GET http://local.com/user/resetPassword?a=1;token=route-test-secret-semicolon
Referer: http://local.com/user/resetPassword?a=1;token=route-test-secret-referer-semicolon
HTTP 200

# A proxy in front of Appsmith can pass on the original URL in a header.
GET http://local.com/user/resetPassword
X-Original-URL: /user/resetPassword?token=route-test-secret-original-url
X-Original-URI: /user/resetPassword?token=route-test-secret-original-uri
X-Forwarded-Uri: /user/resetPassword?token=route-test-secret-forwarded-uri
X-Rewrite-URL: /user/resetPassword?token=route-test-secret-rewrite-url
HTTP 200
