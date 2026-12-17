#!/usr/bin/env bash
# Fail when a file an AI agent wrote carries something that looks like a
# credential. The agent jobs hold the model key, and whatever the agent writes
# (patch, summary, review replies) is published to this public repository by a
# later job, so that job scans it first.
#
#   [SECRET_VALUE_VARS="NAME ..."] agent-output-secret-scan.sh <file>...
#
# SECRET_VALUE_VARS names environment variables holding the job's own secrets.
# Their exact values are searched for too, as written, base64 (at each of the
# three byte offsets), base64url and hex, so a key reshaped to dodge the
# patterns below is still caught.
#
# Exit 0: clean. Exit 1: a match (the file and pattern name are printed, never
# the match itself). Missing files are skipped.
set -euo pipefail

declare -A patterns=(
  [anthropic-key]='sk-ant-[A-Za-z0-9_-]{20,}'
  [github-token]='(gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,})'
  [slack-token]='xox[abposr]-[A-Za-z0-9-]{10,}'
  [vault-token]='\bhv[sbr]\.[A-Za-z0-9_-]{20,}'
  [private-key]='-----BEGIN [A-Z ]*PRIVATE KEY-----'
  [aws-key]='\b(AKIA|ASIA)[A-Z0-9]{16}\b'
  [gcp-key]='AIza[0-9A-Za-z_-]{35}'
  # A binary hunk is compressed, so nothing above could see a credential in
  # it. The exports never write one; refuse it rather than upload it unread.
  [binary-patch]='^GIT binary patch'
)

# One fixed-string file per secret variable, removed on exit.
value_dir=$(mktemp -d)
trap 'rm -rf "$value_dir"' EXIT
chmod 700 "$value_dir"
declare -a value_names=()
for var in ${SECRET_VALUE_VARS:-}; do
  value="${!var:-}"
  # Short values would match ordinary text.
  [ "${#value}" -ge 8 ] || continue
  out="${value_dir}/${var}"
  {
    printf '%s\n' "$value"
    printf '%s' "$value" | od -An -v -tx1 | tr -d ' \n'
    printf '\n'
    printf '%s' "$value" | od -An -v -tx1 | tr -d ' \n' | tr 'a-f' 'A-F'
    printf '\n'
    # The first and last base64 characters depend on the bytes around the
    # value, so each encoding is trimmed to the characters the value fixes.
    for pad in '' 'x' 'xx'; do
      b64=$(printf '%s%s' "$pad" "$value" | base64 -w0 | tr -d '=')
      skip=$(( ${#pad} == 0 ? 0 : ${#pad} + 1 ))
      core="${b64:$skip}"
      core="${core:0:$(( ${#core} - 2 ))}"
      [ "${#core}" -ge 8 ] || continue
      printf '%s\n' "$core"
      printf '%s\n' "$core" | tr '+/' '-_'
    done
  } > "$out"
  value_names+=("$var")
done

found=0
n=0
for file in "$@"; do
  [[ -f "$file" ]] || continue
  # A JSON file is also scanned decoded: its readers print the strings, and
  # an escape such as \u0073 hides a credential from the raw bytes.
  # --stream yields every member as parsed, so a value overwritten by a later
  # duplicate key is still scanned; the uploaded file keeps both.
  views=("$file")
  n=$((n + 1))
  decoded="${value_dir}/decoded.${n}"
  if jq -r --stream '(.[0][] | strings), (select(length == 2) | .[1] | strings)' \
    "$file" > "$decoded" 2>/dev/null; then
    views+=("$decoded")
  elif [[ "$file" == *.json ]]; then
    # A lenient reader could still decode what jq refused.
    echo "::error::${file} is not valid JSON; not publishing it."
    found=1
  fi
  # A patch or source file is not JSON, so jq cannot decode a JSON or JS string
  # it carries: \u0073, \u{73} and \x73 escapes are decoded in every file too,
  # repeatedly, so an escape of an escaped backslash is undone as well.
  unescaped="${value_dir}/unescaped.${n}"
  if python3 -I -c '
import re, sys
esc = re.compile(r"\\(?:u([0-9a-fA-F]{4})|u\{([0-9a-fA-F]{1,6})\}|x([0-9a-fA-F]{2}))")
def chr_of(m):
    code = int(next(g for g in m.groups() if g), 16)
    return chr(code) if code < 0x110000 else m.group(0)
text = open(sys.argv[1], encoding="utf-8", errors="replace").read()
for _ in range(3):
    decoded = esc.sub(chr_of, text.replace("\\\\", "\\"))
    if decoded == text:
        break
    text = decoded
sys.stdout.write(text)
' "$file" > "$unescaped"; then
    views+=("$unescaped")
  else
    echo "::error::${file} could not be checked for escaped text; not publishing it."
    found=1
  fi
  # base64 wraps at 76 columns, and a patch prefixes each line with "+", so the
  # exact values are also searched with whitespace removed, with and without
  # the patch's line prefixes.
  squeezed=()
  for view in "${views[@]}"; do
    tr -d ' \t\r\n' < "$view" > "${value_dir}/squeezed.${n}.${#squeezed[@]}"
    squeezed+=("${value_dir}/squeezed.${n}.${#squeezed[@]}")
    sed -E 's/^[-+ ]//' "$view" | tr -d ' \t\r\n' > "${value_dir}/squeezed.${n}.${#squeezed[@]}"
    squeezed+=("${value_dir}/squeezed.${n}.${#squeezed[@]}")
  done
  for view in "${squeezed[@]}"; do
    for var in "${value_names[@]}"; do
      if grep -qaF -f "${value_dir}/${var}" -- "$view"; then
        echo "::error::${file} contains the value of ${var}, possibly encoded and wrapped; not publishing it."
        found=1
      fi
    done
  done
  for view in "${views[@]}"; do
    for name in "${!patterns[@]}"; do
      if grep -qaE -- "${patterns[$name]}" "$view"; then
        echo "::error::${file} contains something that looks like a ${name}; not publishing it."
        found=1
      fi
    done
    for var in "${value_names[@]}"; do
      if grep -qaF -f "${value_dir}/${var}" -- "$view"; then
        echo "::error::${file} contains the value of ${var}, possibly encoded; not publishing it."
        found=1
      fi
    done
  done
done
exit "$found"
