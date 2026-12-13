#!/usr/bin/env zsh

REPO_ROOT="${0:A:h}"
cd "$REPO_ROOT" || exit 1

"$REPO_ROOT/tools/showcase" "$@"
rc=$?

if [[ $rc -ne 0 ]]; then
  echo ""
  echo "Showcase exited with code $rc."
  read -r "?Press Enter to close..."
fi

exit $rc
