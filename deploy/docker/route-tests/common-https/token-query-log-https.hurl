# The HTTPS site writes the same access log. entrypoint.sh reads the log at the end.
GET https://custom-domain.com/user/resetPassword?token=route-test-secret-https&https=kept
Referer: https://custom-domain.com/user/resetPassword?token=route-test-secret-https-referer
HTTP 200
