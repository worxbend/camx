#!/usr/bin/env bash
# Install the camx CLI from a GitHub release.
#
#   curl --proto '=https' --tlsv1.2 -sSfL \
#     https://github.com/worxbend/camx/releases/latest/download/install.sh | bash
#
# Linux amd64 and arm64 only. Each release asset is a tar.gz of one GraalVM
# image built on Ubuntu 24.04, so the host needs glibc 2.39 or newer. The
# script checks that archive's digest in SHA256SUMS before it extracts.
#
# Review the file before you run it:
#   curl --proto '=https' --tlsv1.2 -fsSLO \
#     https://github.com/worxbend/camx/releases/latest/download/install.sh
#   less install.sh && bash install.sh

readonly CAMX_REPO="worxbend/camx"
readonly CAMX_BIN_NAME="camx"
readonly CAMX_MIN_GLIBC="2.39"

# pipefail is not POSIX. Refuse other shells before that option is set.
case "${BASH_VERSION:-}" in
'')
  printf 'camx: error: this installer requires bash. Pipe it into bash:\n' >&2
  printf "  curl --proto '=https' --tlsv1.2 -sSfL https://github.com/%s/releases/latest/download/install.sh | bash\n" \
    "$CAMX_REPO" >&2
  exit 1
  ;;
*) ;;
esac

set -euo pipefail
shopt -s inherit_errexit

usage() {
  cat <<'USAGE'
Usage: install.sh [options]

Install the camx CLI from a GitHub release after checking the archive SHA-256.

Options:
  --version TAG    Release tag to install (default: latest)
  --bin-dir DIR    Install directory (default: $HOME/.local/bin)
  --dry-run        Print the download and the install path, then exit
  --uninstall      Remove the camx binary from the install directory
  --help, -h       Show this help

Environment:
  CAMX_INSTALL_VERSION   Same as --version
  CAMX_INSTALL_DIR       Same as --bin-dir

Linux amd64 and arm64 only. Other systems build from source in cli/.
USAGE
}

log() {
  printf 'camx: %s\n' "$*" >&2
}

die() {
  printf 'camx: error: %s\n' "$*" >&2
  exit 1
}

require_cmd() {
  local cmd=$1
  command -v "$cmd" >/dev/null 2>&1 || die "$cmd is required"
}

version_ok() {
  local version=$1
  [[ -n $version ]] || return 1
  [[ $version == latest ]] && return 0
  # A tag is a path segment. Dot-dot would let the URL climb out of the release.
  [[ $version != *..* && -z ${version//[0-9A-Za-z._+-]/} ]]
}

arch_slug() {
  local arch=$1
  case "$arch" in
  x86_64 | amd64) printf '%s\n' "linux-amd64" ;;
  aarch64 | arm64) printf '%s\n' "linux-arm64" ;;
  *) return 1 ;;
  esac
}

archive_name() {
  local version=$1 arch=$2 slug
  version_ok "$version" || return 1
  [[ $version != latest ]] || return 1
  slug=$(arch_slug "$arch") || return 1
  printf 'camx-%s-%s.tar.gz\n' "$version" "$slug"
}

tag_from_latest_url() {
  local url=$1 tag
  tag=${url##*/}
  tag=${tag%%\?*}
  version_ok "$tag" || return 1
  [[ $tag != latest ]] || return 1
  printf '%s\n' "$tag"
}

detect_slug() {
  local os arch
  os=$(uname -s 2>/dev/null || echo unknown)
  arch=$(uname -m 2>/dev/null || echo unknown)
  if [[ $os != Linux ]]; then
    die "prebuilt binaries are published for Linux only (this system reports $os). Build from source in cli/"
  fi
  arch_slug "$arch" || die "unsupported CPU architecture $arch. camx publishes linux/amd64 and linux/arm64 only"
}

resolve_latest_tag() {
  local url
  require_cmd curl
  url=$(curl --proto '=https' --proto-redir '=https' --tlsv1.2 \
    --location --max-redirs 5 --max-time 30 --retry 2 \
    -fsSL -o /dev/null -w '%{url_effective}' \
    "https://github.com/${CAMX_REPO}/releases/latest") || return 1
  tag_from_latest_url "$url"
}

archive_is_camx() {
  local archive=$1 member
  member=$(tar -tzf "$archive") || return 1
  [[ $member == camx || $member == ./camx ]]
}

require_glibc() {
  local line version oldest
  require_cmd ldd
  line=$(ldd --version 2>&1 | head -n 1 || true)
  case "$line" in
  *"GNU libc"* | *GLIBC*) ;;
  *) die "unsupported C library: ${line:-unknown}. camx requires glibc $CAMX_MIN_GLIBC or newer" ;;
  esac
  version=$(printf '%s\n' "$line" | sed -n 's/.* \([0-9][0-9.]*\)$/\1/p')
  [[ -n $version ]] || die "could not read the glibc version. camx requires glibc $CAMX_MIN_GLIBC or newer"
  oldest=$(printf '%s\n%s\n' "$CAMX_MIN_GLIBC" "$version" | sort -V | head -n 1)
  [[ $oldest == "$CAMX_MIN_GLIBC" ]] || die "glibc $version is too old. camx requires glibc $CAMX_MIN_GLIBC or newer"
}

release_base() {
  local version=$1
  if [[ $version == latest ]]; then
    printf 'https://github.com/%s/releases/latest/download\n' "$CAMX_REPO"
  else
    printf 'https://github.com/%s/releases/download/%s\n' "$CAMX_REPO" "$version"
  fi
}

fetch() {
  local url=$1 out=$2
  case "$url" in
  "https://github.com/${CAMX_REPO}/releases/"*) ;;
  *) die "refusing to download from outside the camx GitHub releases" ;;
  esac
  if command -v curl >/dev/null 2>&1; then
    curl --proto '=https' --proto-redir '=https' --tlsv1.2 \
      --location --max-redirs 5 --max-time 300 --retry 2 \
      -sSf "$url" -o "$out"
  elif command -v wget >/dev/null 2>&1; then
    wget --https-only --secure-protocol=TLSv1_2 --max-redirect 5 \
      --timeout 300 --tries 3 -q "$url" -O "$out"
  else
    die "curl or wget is required"
  fi
}

sha256_of() {
  local file=$1 digest
  if command -v sha256sum >/dev/null 2>&1; then
    digest=$(sha256sum -- "$file" | awk '{print $1}')
  elif command -v shasum >/dev/null 2>&1; then
    digest=$(shasum -a 256 -- "$file" | awk '{print $1}')
  elif command -v openssl >/dev/null 2>&1; then
    digest=$(openssl dgst -sha256 -- "$file" | awk '{print $NF}')
  else
    die "sha256sum, shasum, or openssl is required"
  fi
  printf '%s' "$digest" | tr 'A-F' 'a-f'
}

checksum_for() {
  local sum_file=$1 asset=$2 expected
  [[ -s $sum_file ]] || return 1
  expected=$(awk -v name="$asset" '
    {
      hash = $1
      file = $2
      sub(/^\.\//, "", file)
      if (file == name) {
        print hash
        found = 1
        exit
      }
    }
    END { if (!found) exit 1 }
  ' "$sum_file" | tr -d '\r' | tr 'A-F' 'a-f') || return 1
  [[ ${#expected} -eq 64 && -z ${expected//[0-9a-f]/} ]] || return 1
  printf '%s\n' "$expected"
}

verify_digest() {
  local bin_file=$1 expected=$2 actual
  [[ -s $bin_file ]] || die "the downloaded binary is empty"
  actual=$(sha256_of "$bin_file")
  if [[ $expected != "$actual" ]]; then
    rm -f -- "$bin_file"
    return 1
  fi
}

warn_if_not_on_path() {
  local dir=$1
  case ":${PATH:-}:" in
  *":$dir:"*) return 0 ;;
  esac
  log "$dir is not on PATH"
  # shellcheck disable=SC2016 # $PATH is text for the user to paste
  printf '  Add it, then open a new shell: export PATH="%s:$PATH"\n' "$dir" >&2
}

do_uninstall() {
  local dest="$1/$CAMX_BIN_NAME"
  if [[ -d $dest ]]; then
    die "$dest is a directory"
  fi
  if [[ -e $dest || -L $dest ]]; then
    rm -f -- "$dest"
    log "removed $dest"
  else
    log "nothing to remove at $dest"
  fi
}

anchor_dir() {
  local dir=$1
  case "$dir" in
  /*) printf '%s\n' "$dir" ;;
  *) printf '%s\n' "$(pwd)/$dir" ;;
  esac
}

main() {
  local version="${CAMX_INSTALL_VERSION:-latest}"
  local bin_dir="${CAMX_INSTALL_DIR:-${HOME:?set CAMX_INSTALL_DIR or HOME}/.local/bin}"
  local dry_run=0 uninstall=0
  local slug="" archive="" base="" tmp="" expected=""

  while [[ $# -gt 0 ]]; do
    case "$1" in
    --version)
      [[ $# -ge 2 ]] || die "missing value for --version"
      version=$2
      shift 2
      ;;
    --version=*)
      version=${1#--version=}
      shift
      ;;
    --bin-dir)
      [[ $# -ge 2 ]] || die "missing value for --bin-dir"
      bin_dir=$2
      shift 2
      ;;
    --bin-dir=*)
      bin_dir=${1#--bin-dir=}
      shift
      ;;
    --dry-run)
      dry_run=1
      shift
      ;;
    --uninstall)
      uninstall=1
      shift
      ;;
    --help | -h)
      usage
      exit 0
      ;;
    *)
      die "unknown option: $1"
      ;;
    esac
  done

  version_ok "$version" || die "invalid version '$version'. Use latest or a tag such as v1.2.3"
  [[ -n $bin_dir ]] || die "the install directory must not be empty"
  bin_dir=$(anchor_dir "$bin_dir")

  if [[ $uninstall -eq 1 ]]; then
    do_uninstall "$bin_dir"
    return 0
  fi

  slug=$(detect_slug)
  require_glibc

  if [[ $dry_run -eq 1 ]]; then
    printf 'camx install dry run. Nothing was downloaded.\n'
    if [[ $version == latest ]]; then
      printf '  archive:  camx-<tag>-%s.tar.gz\n' "$slug"
      printf '  checksum: https://github.com/%s/releases/latest/download/SHA256SUMS\n' "$CAMX_REPO"
    else
      base=$(release_base "$version")
      printf '  archive:  %s/camx-%s-%s.tar.gz\n' "$base" "$version" "$slug"
      printf '  checksum: %s/SHA256SUMS\n' "$base"
    fi
    printf '  install:  %s/%s\n' "$bin_dir" "$CAMX_BIN_NAME"
    return 0
  fi

  if [[ $version == latest ]]; then
    version=$(resolve_latest_tag) || die "could not resolve the latest release tag"
  fi
  archive=$(archive_name "$version" "$(uname -m)") || die "could not name the release archive"
  base=$(release_base "$version")
  require_cmd install
  require_cmd tar
  tmp=$(mktemp -d)
  # shellcheck disable=SC2064
  trap "rm -rf -- $(printf '%q' "$tmp")" EXIT
  fetch "$base/$archive" "$tmp/$archive"
  fetch "$base/SHA256SUMS" "$tmp/SHA256SUMS"
  expected=$(checksum_for "$tmp/SHA256SUMS" "$archive") || die "SHA256SUMS has no digest for $archive"
  verify_digest "$tmp/$archive" "$expected" \
    || die "checksum mismatch for the download. The file was deleted and nothing was installed"
  archive_is_camx "$tmp/$archive" || die "the archive must contain only the camx binary"
  tar -C "$tmp" -xzf "$tmp/$archive" camx
  "$tmp/camx" --help >/dev/null \
    || die "the prebuilt camx cannot run on this system. It needs glibc $CAMX_MIN_GLIBC or newer. Build from source in cli/"
  if [[ -d $bin_dir/$CAMX_BIN_NAME ]]; then
    die "$bin_dir/$CAMX_BIN_NAME is a directory"
  fi
  mkdir -p -- "$bin_dir"
  # Write beside the old binary, then rename, so a failed copy leaves the old one.
  rm -f -- "$bin_dir/.$CAMX_BIN_NAME.partial"
  install -m 0755 -- "$tmp/camx" "$bin_dir/.$CAMX_BIN_NAME.partial"
  mv -f -- "$bin_dir/.$CAMX_BIN_NAME.partial" "$bin_dir/$CAMX_BIN_NAME"
  log "installed $bin_dir/$CAMX_BIN_NAME"
  warn_if_not_on_path "$bin_dir"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  main "$@"
fi
