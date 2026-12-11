#!/usr/bin/env bash
set -euo pipefail

fail() {
  printf 'ERROR: %s\n' "$*" >&2
  exit 1
}

[[ $# -ge 2 ]] || fail "Usage: publish-staged-maven.sh STAGING_ROOT RELATIVE_ARTIFACT_PATH..."
staging_root="$1"
shift
repo_url="https://repo.rus-crafting.ru/grocermc"
auth_url="https://repo.rus-crafting.ru/api/auth/me"
# CI can lose a connection to Reposilite. Retry reads only, never an ambiguous upload.
read_retry=(--connect-timeout 8 --retry 5 --retry-delay 2 --retry-max-time 75)
work_dir="$(mktemp -d)"
password=""
trap 'unset password; rm -rf "$work_dir"' EXIT
chmod 700 "$work_dir"

for relative in "$@"; do
  case "$relative" in
    /*|*../*|../*|*\\*) fail "Artifact paths must be relative Maven repository paths" ;;
    *.jar|*.pom|*.module) ;;
    *) fail "Unsupported staged artifact type: $relative" ;;
  esac
  [[ "$relative" != *$'\n'* && "$relative" != *$'\r'* && "$relative" != *' '* ]] ||
    fail "Artifact paths cannot contain whitespace"
  [[ -s "$staging_root/$relative" ]] || fail "Staged artifact is missing or empty: $relative"
done

check_public_files() {
  local phase="$1" timeout="$2" mismatch="$3"
  shift 3
  local index=0 relative status local_sha remote_sha
  local -a requests=()
  for relative in "$@"; do
    requests+=(--output "$work_dir/$phase-$index" --url "${repo_url%/}/$relative")
    index=$((index + 1))
  done

  # One sequential curl invocation allows connection reuse within each phase.
  curl --disable "${read_retry[@]}" --fail-early --globoff --location --silent --show-error \
    --max-time "$timeout" --write-out '%{http_code}\n' "${requests[@]}" > "$work_dir/$phase-status" ||
    fail "Could not read public artifacts during $phase"

  index=0
  {
    for relative in "$@"; do
      IFS= read -r status || fail "Missing HTTP result during $phase: $relative"
      if [[ "$status" == 404 && "$phase" == preflight ]]; then
        missing_files+=("$relative")
      elif [[ "$status" == 200 ]]; then
        local_sha="$(sha256sum < "$staging_root/$relative")"
        remote_sha="$(sha256sum < "$work_dir/$phase-$index")"
        [[ "$local_sha" == "$remote_sha" ]] || fail "$mismatch: $relative"
      else
        fail "Could not read public artifact during $phase: $relative (HTTP $status)"
      fi
      index=$((index + 1))
    done
    if IFS= read -r status || [[ -n "$status" ]]; then
      fail "Unexpected extra HTTP results during $phase"
    fi
  } < "$work_dir/$phase-status"
}

# Verify every existing coordinate before making any upload.
missing_files=()
check_public_files preflight 30 "Immutable coordinate conflict" "$@"

if [[ ${#missing_files[@]} -gt 0 ]]; then
  username="${REPOSILITE_PUBLISH_USERNAME:-arc-publisher}"
  password="${REPOSILITE_PUBLISH_PASSWORD:-}"
  [[ -n "$password" ]] || fail "REPOSILITE_PUBLISH_PASSWORD is required to publish missing artifacts"
  case "$username$password" in
    *$'\n'*|*$'\r'*|*' '*) fail "Publisher credentials cannot contain spaces or newlines" ;;
  esac

  netrc_file="$work_dir/netrc"
  printf 'machine repo.rus-crafting.ru\nlogin %s\npassword %s\n' "$username" "$password" > "$netrc_file"
  chmod 600 "$netrc_file"
  unset password

  curl "${read_retry[@]}" --fail --silent --show-error --max-time 30 --netrc-file "$netrc_file" "$auth_url" -o /dev/null ||
    fail "Reposilite publisher credential was rejected"

  for relative in "${missing_files[@]}"; do
    curl --fail --silent --show-error --max-time 120 --netrc-file "$netrc_file" \
      --upload-file "$staging_root/$relative" "${repo_url%/}/$relative"
  done
fi

# Verify anonymous reads of all versioned artifacts, including existing matches.
check_public_files readback 120 "Anonymous readback checksum mismatch" "$@"

printf 'Published and verified %s immutable Maven files.\n' "$#"
