#!/usr/bin/env bash
# Whether a key, a token or a password has got into Git, where everybody could read it: the whole history of all branches, because
# what was once pushed stays readable, and what is about to be committed.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
cd "$(dirname "$0")/.."
[ "$(git rev-parse --is-shallow-repository)" = false ] || die "this clone has only a part of the history, and so would the answer: git fetch --unshallow, or fetch-depth: 0 in a workflow"
gitleaks git --no-banner --redact .
gitleaks git --no-banner --redact --staged .
