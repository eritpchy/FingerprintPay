#!/system/bin/sh
sh "${0%/*}/runtime-status.sh" clear-installation || :
# Credentials remain in the independent store for reinstall and framework changes.
exit 0
