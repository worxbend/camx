#!/usr/bin/env bash
# Exercises the installer without GitHub. Network stays closed.
set -euo pipefail
shopt -s inherit_errexit

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=install.sh
# shellcheck source-path=SCRIPTDIR
source "$root/install.sh"

fail() {
  printf 'install_test: %s\n' "$*" >&2
  exit 1
}

version_ok latest || fail "latest was rejected"
version_ok v1.2.3 || fail "v1.2.3 was rejected"
if version_ok 'not/a/tag'; then
  fail "a slash in the tag was accepted"
fi
if version_ok 'v..1'; then
  fail "a dot-dot tag was accepted"
fi

[[ $(archive_name v1.2.3 x86_64) == camx-v1.2.3-linux-amd64.tar.gz ]] || fail "amd64 archive name"
[[ $(archive_name v1.2.3 aarch64) == camx-v1.2.3-linux-arm64.tar.gz ]] || fail "arm64 archive name"
if archive_name v1.2.3 armv7 >/dev/null; then
  fail "armv7 was accepted"
fi
if archive_name latest x86_64 >/dev/null; then
  fail "latest was used inside an archive name"
fi
[[ $(tag_from_latest_url 'https://github.com/worxbend/camx/releases/tag/v1.2.3') == v1.2.3 ]] \
  || fail "latest redirect tag"
if tag_from_latest_url 'https://github.com/worxbend/camx/releases/latest' >/dev/null; then
  fail "an unresolved latest URL was accepted"
fi

tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
printf 'hello' >"$tmp/camx"
hash=$(sha256_of "$tmp/camx")
printf '%s  ./%s\n' "$hash" camx-v1.2.3-linux-amd64.tar.gz >"$tmp/SHA256SUMS"
[[ $(checksum_for "$tmp/SHA256SUMS" camx-v1.2.3-linux-amd64.tar.gz) == "$hash" ]] || fail "digest lookup"
if checksum_for "$tmp/SHA256SUMS" camx-v1.2.3-linux-arm64.tar.gz >/dev/null; then
  fail "a missing asset returned a digest"
fi
tar -C "$tmp" -czf "$tmp/ok.tar.gz" camx
archive_is_camx "$tmp/ok.tar.gz" || fail "a single camx member was rejected"
printf 'other' >"$tmp/other"
tar -C "$tmp" -czf "$tmp/extra.tar.gz" camx other
if archive_is_camx "$tmp/extra.tar.gz"; then
  fail "an extra archive member was accepted"
fi

printf 'nope' >"$tmp/bad"
if verify_digest "$tmp/bad" "$hash"; then
  fail "a mismatched file was accepted"
fi
[[ ! -e $tmp/bad ]] || fail "a mismatched file was left on disk"

dry=$("$root/install.sh" --dry-run)
printf '%s\n' "$dry" | grep -E -q 'linux-(amd64|arm64)\.tar\.gz' || fail "dry run did not name the archive"
printf '%s\n' "$dry" | grep -q 'SHA256SUMS' || fail "dry run did not name the checksum file"

if "$root/install.sh" --version 'not/a/tag' --dry-run >/dev/null 2>&1; then
  fail "a bad tag reached the dry run"
fi

"$root/install.sh" --help >/dev/null
"$root/install.sh" --uninstall --bin-dir "$tmp/missing-bin"

printf 'install_test: ok\n'
