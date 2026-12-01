#!/bin/sh
# Example vault password *client* script: ansible (and AnsiVault) run it as `secrets-client.sh --vault-id <id>`
# and use its stdout as the password. A real one would ask a secret manager instead of hard coding them.
# Exit code 2: no password for that vault id. Messages go to stderr, never to stdout.
[ "$1" = "--vault-id" ] || { echo "usage: $0 --vault-id <id>" >&2; exit 1; }
case "$2" in
  ops) echo "ops-password" ;;
  qa) echo "qa-password" ;;
  *) echo "no password for vault id '$2'" >&2; exit 2 ;;
esac
