#!/usr/bin/env bash
# Reads raw container logs on stdin and prints a summary that is safe for a public Actions log:
# counts per level, exception type names and HTTP error codes. No part of a message is ever printed.
set -Eeuo pipefail
export LC_ALL=C

raw="$(sed -E 's/\x1b\[[0-9;]*m//g')"

count_level() {
    grep -cE "^(\[[a-z-]+\] )?[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9:.,]+ +($1) " <<<"$raw" || true
}

# $1 = label; stdin = one code per line, already reduced to letters or digits
print_codes() {
    sort | uniq -c | sort -rn | sed -n 1,20p | while read -r count code; do
        printf '[log-summary] %s=%s count=%s\n' "$1" "$code" "$count"
    done
}

printf '[log-summary] lines=%s errors=%s warnings=%s\n' \
    "$(grep -c . <<<"$raw" || true)" "$(count_level ERROR)" "$(count_level 'WARN|WARNING')"

{ grep -oE '(^|[^A-Za-z0-9_])[A-Z][A-Za-z]{2,60}(Exception|Error)($|[^A-Za-z0-9_])' <<<"$raw" || true; } |
    tr -cd 'A-Za-z\n' | print_codes failure

{ grep -oE '(status=|HTTP )[45][0-9]{2}($|[^0-9A-Za-z])' <<<"$raw" || true; } |
    tr -cd '0-9\n' | print_codes http_status
