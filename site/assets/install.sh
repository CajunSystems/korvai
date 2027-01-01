#!/bin/sh
# Installs Korvai, or updates it:
#
#   curl -fsSL https://cajunsystems.github.io/korvai/install.sh | sh
#
# With a JDK from 25.0.3 on, it is the one for the JVM, and else the native one, which needs no Java. To choose, or for another
# version than the latest:
#
#   curl -fsSL https://cajunsystems.github.io/korvai/install.sh | sh -s -- --native --version 0.5.0
#
# All of it goes to ~/.korvai/app and ~/.korvai/bin, or below KORVAI_HOME. No other file is changed.
set -eu

fail() {
  echo "install: $*" >&2
  exit 1
}

get() { # <file>: to $new, if its checksum is right
  echo "getting $from/$1"
  curl -fsSL --retry 3 -o "$new/$1" "$from/$1" || fail "could not get $from/$1"
  sum=$(awk -v f="$1" '$2 == f { print $1 }' "$new/SHA256SUMS")
  [ -n "$sum" ] || fail "SHA256SUMS has no $1"
  if command -v sha256sum > /dev/null; then is=$(sha256sum "$new/$1"); else is=$(shasum -a 256 "$new/$1"); fi
  [ "${is%% *}" = "$sum" ] || fail "$1 is damaged: its checksum is ${is%% *} and not $sum"
}

try() { # <file>: unpacks it, and says whether it runs here
  get "$1"
  rm -rf "$new/app"
  mkdir "$new/app"
  tar -xzf "$new/$1" -C "$new/app" --strip-components 1
  said=$("$new/app/bin/korvai" --version 2>&1)
}

native() {
  case "$(uname -s) $(uname -m)" in
    "Linux x86_64") file=korvai-linux-x64.tar.gz ;;
    "Linux aarch64" | "Linux arm64") file=korvai-linux-arm64.tar.gz ;;
    "Darwin arm64") file=korvai-macos-arm64.tar.gz ;;
    *) fail "there is no native korvai for $(uname -s) on $(uname -m). Install JDK 25.0.3 or later, and run this again" ;;
  esac
  try "$file" || fail "the native korvai does not run here. Install JDK 25.0.3 or later, and run this again. It said: $said"
}

main() {
  kind=any
  version=latest
  while [ $# -gt 0 ]; do
    case "$1" in
      --native) kind=native ;;
      --jvm) kind=jvm ;;
      --version)
        [ $# -gt 1 ] || fail "--version needs one, such as 0.5.0"
        version=${2#v}
        shift
        ;;
      *) fail "there is no option $1, only --native, --jvm and --version <number>" ;;
    esac
    shift
  done
  for tool in curl tar awk; do
    command -v "$tool" > /dev/null || fail "needs $tool"
  done

  from=${KORVAI_RELEASES:-https://github.com/CajunSystems/korvai/releases}
  if [ "$version" = latest ]; then from=$from/latest/download; else from=$from/download/v$version; fi
  home=${KORVAI_HOME:-$HOME/.korvai}
  mkdir -p "$home/bin"
  new=$(mktemp -d "$home/new.XXXXXX")
  trap 'rm -rf "$new"' EXIT
  trap 'exit 1' HUP INT TERM
  curl -fsSL --retry 3 -o "$new/SHA256SUMS" "$from/SHA256SUMS" || fail "could not get $from/SHA256SUMS"

  # Whether a JDK is one for Korvai, korvai itself says best.
  if [ $kind = native ]; then
    native
  elif [ -n "${JAVA_HOME:-}" ] || command -v java > /dev/null; then
    if ! try korvai.tar.gz; then
      [ $kind = any ] || fail "this needs JDK 25.0.3 or later. It said: $said"
      echo "the Java that is here is not JDK 25.0.3 or later, so this takes the native korvai"
      native
    fi
  else
    [ $kind = any ] || fail "--jvm needs JDK 25.0.3 or later, and there is no java"
    native
  fi

  # The old one stays until the new one has run.
  if [ -e "$home/app" ]; then mv "$home/app" "$new/old"; fi
  mv "$new/app" "$home/app"
  ln -sf ../app/bin/korvai "$home/bin/korvai"
  echo "installed $said"
  case ":$PATH:" in
    *":$home/bin:"*) ;;
    *)
      echo
      echo "To use it, add this line to the profile of your shell, such as ~/.bashrc or ~/.zshrc:"
      echo
      echo "  export PATH=\"$home/bin:\$PATH\""
      ;;
  esac
}

# All of it is in functions, so that nothing happens if only a part of this file arrives.
main "$@"
