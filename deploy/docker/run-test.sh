#!/bin/bash

set -o errexit
set -o pipefail
set -o nounset
set -o xtrace

# User credential to register on app
email=example%40appsmith.com
password=dummypass123

# Backend API
status_code="$(
  curl --silent --show-error --output /dev/null --write-out "%{http_code}" "http://localhost/api/v1/users/me"
)"

# Create the first account. A new instance has form signup off, so this uses the setup endpoint. A refused request also
# answers 302, with the error in the redirect URL.
register_result="$(curl --silent --show-error \
  --request POST --write-out "%{http_code} %{redirect_url}" --silent --output /dev/null \
  --header "Content-Type: application/x-www-form-urlencoded" \
  --header "Origin: http://localhost" \
  --header "X-Requested-By: Appsmith" \
  --data-raw "email=$email&password=$password" \
  "http://localhost/api/v1/users/super"
)"

# Login
status_code_login="$(curl --silent --show-error \
  --request POST --write-out "%{http_code}" --silent --output /dev/null \
  --header "Referer: http://localhost/user/login" \
  --header "X-Requested-By: Appsmith" \
  --data-raw "username=$email&password=$password" \
  "http://localhost/api/v1/login"
)"

count_fail=0

if [[ $status_code -eq 200 ]]; then
    echo "Api backend succeeded, status code: $status_code"
else
    echo "Api backend failed, status code: $status_code"
    count_fail=$((count_fail + 1))
fi

if [[ $register_result == 302* && $register_result != *error=* ]]; then
    echo "Register succeeded, result: $register_result"
else
    echo "Register failed, result: $register_result"
    count_fail=$((count_fail + 1))
fi

if [[ $status_code_login -eq 302 ]]; then
    echo "Login succeeded, status code: $status_code_login"
else
    echo "Login failed, status code: $status_code_login"
    count_fail=$((count_fail + 1))
fi

if [[ $count_fail -eq 0 ]]; then
    echo "SUCCEEDED!!!"
    exit 0
else
    echo "FAILED!!!"
    exit 1
fi
