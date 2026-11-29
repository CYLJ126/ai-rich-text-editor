#!/bin/sh
set -eu
umask 077
test_dir=$(mktemp -d)
trap 'rm -rf "$test_dir"' 0
generate() { java -cp '/app/bootstrap:/app/bootstrap/*' DeploymentSecrets "$1" "$2"; }
generate "$test_dir/first" "$test_dir/first.env"
original=$(sha256sum "$test_dir/first/security.properties")
generate "$test_dir/first" "$test_dir/repeated.env"
test "$original" = "$(sha256sum "$test_dir/first/security.properties")"
cmp "$test_dir/first.env" "$test_dir/repeated.env"
generate "$test_dir/second" "$test_dir/second.env"
! cmp -s "$test_dir/first.env" "$test_dir/second.env"
. "$test_dir/first.env"
generate "$test_dir/imported" "$test_dir/imported.env"
cmp "$test_dir/first.env" "$test_dir/imported.env"
export SECURITY_SM2_PUBLICKEY=04deadbeef
if generate "$test_dir/invalid" "$test_dir/invalid.env" > /dev/null 2>&1; then
    echo 'Mismatched SM2 keys were accepted' >&2
    exit 1
fi
test ! -e "$test_dir/invalid/security.properties"
test "$(stat -c '%a' "$test_dir/first/security.properties")" = 600
echo 'PASS: generation, reuse, independent installations, explicit import, pair validation, permissions'

unset SECURITY_SM2_PUBLICKEY
for invalid_key in '' 'invalid-base64!' 'c2hvcnQ='; do
    if ARTE_AI_ENABLED=true ARTE_MODEL_CREDENTIAL_KEY="$invalid_key" \
            generate "$test_dir/invalid-model" "$test_dir/invalid-model.env" >"$test_dir/model-error.log" 2>&1; then
        echo 'Invalid AI model key was accepted' >&2
        exit 1
    fi
    grep -q 'ARTE_MODEL_CREDENTIAL_KEY' "$test_dir/model-error.log"
    test ! -e "$test_dir/invalid-model/security.properties"
done
ARTE_AI_ENABLED=true ARTE_MODEL_CREDENTIAL_KEY=AAAAAAAAAAAAAAAAAAAAAA== \
    generate "$test_dir/valid-model" "$test_dir/valid-model.env"
ARTE_AI_ENABLED=false ARTE_MODEL_CREDENTIAL_KEY= \
    generate "$test_dir/disabled-ai" "$test_dir/disabled-ai.env"
echo 'PASS: AI model credential key validation and AI-disabled startup'
