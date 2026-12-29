#!/system/bin/sh
# Bounded reboot-state guard.  This script only validates and archives private
# runtime state; it must never touch network objects, processes, or sysctls.

umask 077

ACTION=${1:-}
RUNTIME=${2:-}

emit() {
    value=$2
    value=$(printf '%s' "$value" | tr '\r\n' '  ')
    printf '%s=%s\n' "$1" "$value"
}

fail() {
    emit ERROR_CODE "$1"
    emit MESSAGE "$2"
    exit 1
}

is_test_mode() { [ "${URT_TEST_MODE:-0}" = 1 ]; }

usage() {
    emit ERROR_CODE INVALID_ARGUMENTS
    emit MESSAGE "usage: urt-boot-state.sh check|reconcile RUNTIME"
    exit 1
}

case "$ACTION" in
    check|reconcile) ;;
    *) usage ;;
esac
[ -n "$RUNTIME" ] || usage

case "$RUNTIME" in
    /*) ;;
    *) fail UNSAFE_STATE_DIR "runtime path must be absolute" ;;
esac
case "$RUNTIME" in
    /|*/../*|*/..|*/./*|*/.) fail UNSAFE_STATE_DIR "runtime path contains an unsafe component" ;;
esac

# Android app data isolation maps user 0 to /data/data inside the app mount
# namespace. Accept only that system alias, while checking all private parents.
reject_symlink_path() {
    path=$1
    while [ "$path" != / ]; do
        if [ -L "$path" ]; then
            if ! is_test_mode && [ "$path" = /data/user/0 ] \
                && [ "$(readlink "$path")" = /data/data ]; then :
            else return 1; fi
        fi
        next=$(dirname "$path") || return 1
        [ "$next" != "$path" ] || break
        path=$next
    done
    return 0
}

if is_test_mode; then
    case "$RUNTIME" in
        /tmp/*|/private/tmp/*|/data/*|/e/*|/[a-zA-Z]/*) ;;
        *) fail UNSAFE_STATE_DIR "test runtime path is outside a task temp directory" ;;
    esac
else
    case "$RUNTIME" in
        /data/user/0/io.github.thesmallhancat.tetherback/files/runtime|/data/data/io.github.thesmallhancat.tetherback/files/runtime) ;;
        *) fail UNSAFE_STATE_DIR "runtime must be the APK private files/runtime directory" ;;
    esac
fi
reject_symlink_path "$RUNTIME" || fail UNSAFE_STATE_DIR "runtime or one of its parents is a symlink"

if [ ! -e "$RUNTIME" ]; then
    emit BOOT_RECOVERY NONE
    emit MESSAGE "runtime is absent; no boot recovery is needed"
    exit 0
fi
[ -d "$RUNTIME" ] || fail UNSAFE_STATE_DIR "runtime must be a directory"
[ ! -L "$RUNTIME" ] || fail UNSAFE_STATE_DIR "runtime must not be a symlink"

if ! is_test_mode; then
    runtime_owner=$(stat -c '%u' "$RUNTIME" 2>/dev/null) || fail UNSAFE_STATE_DIR "cannot inspect runtime ownership"
    [ "$runtime_owner" = 0 ] || fail UNSAFE_STATE_DIR "runtime must be root-owned"
fi

for protected in "$RUNTIME/config" "$RUNTIME/phone.config" "$RUNTIME/upstream" "$RUNTIME/upstream/state"; do
    [ ! -L "$protected" ] || fail UNSAFE_STATE_DIR "protected runtime state must not be a symlink"
done

# Reconcile locks beside runtime, so the lock inode survives the atomic runtime
# rename.  It must be held before metadata classification to serialize two
# concurrent reconcilers that could otherwise both archive the same state.
files_parent=$(dirname "$RUNTIME") || fail UNSAFE_STATE_DIR "cannot resolve runtime parent"
reject_symlink_path "$files_parent" || fail UNSAFE_STATE_DIR "runtime parent is a symlink"
[ -d "$files_parent" ] || fail UNSAFE_STATE_DIR "runtime parent directory is missing"
if ! is_test_mode; then
    files_owner=$(stat -c '%u' "$files_parent" 2>/dev/null) || fail UNSAFE_STATE_DIR "cannot inspect files ownership"
    package_dir=$(dirname "$files_parent") || fail UNSAFE_STATE_DIR "cannot resolve package directory"
    package_owner=$(stat -c '%u' "$package_dir" 2>/dev/null) || fail UNSAFE_STATE_DIR "cannot inspect package ownership"
    case "$files_owner" in
        ''|*[!0-9]*) fail UNSAFE_STATE_DIR "files ownership is invalid" ;;
    esac
    case "$package_owner" in
        ''|*[!0-9]*) fail UNSAFE_STATE_DIR "package ownership is invalid" ;;
    esac
    [ "$files_owner" = "$package_owner" ] || fail UNSAFE_STATE_DIR "files directory owner differs from package owner"
    [ "$package_owner" -ge 10000 ] 2>/dev/null || fail UNSAFE_STATE_DIR "package owner is not an application uid"
fi

archive_root=$files_parent/runtime-boot-archives
if [ "$ACTION" = reconcile ]; then
    [ ! -L "$archive_root" ] || fail UNSAFE_STATE_DIR "archive parent must not be a symlink"
    if [ -e "$archive_root" ] && [ ! -d "$archive_root" ]; then
        fail ARCHIVE_CREATE_FAILED "archive parent is not a directory"
    fi
    lock_file=$files_parent/.urt-boot-state.lock
    [ ! -L "$lock_file" ] || fail ARCHIVE_LOCK_FAILED "archive lock must not be a symlink"
    command -v flock >/dev/null 2>&1 || fail ARCHIVE_LOCK_FAILED "flock is unavailable"
    exec 9>"$lock_file" || fail ARCHIVE_LOCK_FAILED "cannot open archive lock"
    # mksh marks persistent descriptors close-on-exec; explicitly pass fd 9.
    flock -n 9 9>&9 2>/dev/null || fail ARCHIVE_LOCK_FAILED "another boot recovery is in progress"
fi

if is_test_mode; then
    current_boot=${URT_TEST_BOOT_ID:-}
else
    current_boot=
fi
if [ -z "$current_boot" ]; then
    current_boot=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null) || fail BOOT_ID_UNAVAILABLE "cannot read current kernel boot id"
fi

is_uuid() {
    printf '%s\n' "$1" | awk '
        /^[0-9a-fA-F][0-9a-fA-F]*-[0-9a-fA-F][0-9a-fA-F]*-[0-9a-fA-F][0-9a-fA-F]*-[0-9a-fA-F][0-9a-fA-F]*-[0-9a-fA-F][0-9a-fA-F]*$/ {
            n=split($0, p, "-")
            if (n == 5 && length(p[1]) == 8 && length(p[2]) == 4 && length(p[3]) == 4 && length(p[4]) == 4 && length(p[5]) == 12) exit 0
        }
        { exit 1 }
    '
}

is_uuid "$current_boot" || fail BOOT_ID_INVALID "current boot id is not a UUID"

RECORDED_BOOT=
BOOT_FIELD_COUNT=0
read_boot_fields() {
    file=$1
    [ -f "$file" ] || return 0
    count=$(awk -F= '$1 == "BOOT_ID" { n++ } END { print n + 0 }' "$file" 2>/dev/null) || fail INVALID_STATE_METADATA "cannot read boot identity metadata"
    [ "$count" -gt 0 ] || return 0
    values=$(awk -F= '$1 == "BOOT_ID" { print substr($0, index($0, "=") + 1) }' "$file" 2>/dev/null) || fail INVALID_STATE_METADATA "cannot read boot identity metadata"
    [ -n "$values" ] || fail INVALID_STATE_METADATA "BOOT_ID metadata is empty"
    for value in $values; do
        is_uuid "$value" || fail INVALID_STATE_METADATA "BOOT_ID metadata is not a UUID"
        BOOT_FIELD_COUNT=$((BOOT_FIELD_COUNT + 1))
        if [ -z "$RECORDED_BOOT" ]; then
            RECORDED_BOOT=$value
        elif [ "$RECORDED_BOOT" != "$value" ]; then
            fail CONFLICTING_BOOT_IDS "runtime records conflicting boot identities"
        fi
    done
}

# A stopped upstream alone needs no warning. Reconcile still archives its ID
# before a new base session can write a different boot ID.
idle_upstream_only() {
    [ -f "$RUNTIME/upstream/state" ] || return 1
    for record in config phone.config manifest phone.manifest recovery-required phone-recovery; do
        [ ! -e "$RUNTIME/$record" ] || return 1
    done
    [ "$(awk -F= '$1 == "UPSTREAM_STATE" { print $0 }' "$RUNTIME/upstream/state")" = "UPSTREAM_STATE=IDLE" ]
}

read_boot_fields "$RUNTIME/config"
read_boot_fields "$RUNTIME/phone.config"
if [ "$ACTION" = reconcile ] || ! idle_upstream_only; then
    read_boot_fields "$RUNTIME/upstream/state"
fi

if [ "$BOOT_FIELD_COUNT" = 0 ]; then
    emit BOOT_RECOVERY NONE
    emit MESSAGE "runtime holds no boot-scoped state"
    exit 0
fi
if [ "$RECORDED_BOOT" = "$current_boot" ]; then
    emit BOOT_RECOVERY NONE
    emit MESSAGE "runtime belongs to the current boot"
    exit 0
fi
PREVIOUS_BOOT=$RECORDED_BOOT
RECOVERY_METHOD=BOOT_ID

if [ "$ACTION" = check ]; then
    emit BOOT_RECOVERY PREVIOUS_BOOT
    emit ERROR_CODE PREVIOUS_BOOT_STATE
    emit MESSAGE "runtime belongs to a previous boot; reconcile must archive it before mutation"
    exit 1
fi

if [ ! -d "$archive_root" ]; then
    mkdir "$archive_root" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot create archive parent"
fi
chmod 700 "$archive_root" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot protect archive parent"
if ! is_test_mode; then
    archive_owner=$(stat -c '%u' "$archive_root" 2>/dev/null) || fail ARCHIVE_CREATE_FAILED "cannot inspect archive parent ownership"
    [ "$archive_owner" = 0 ] || fail ARCHIVE_CREATE_FAILED "archive parent must be root-owned"
fi

# Re-check the guarded object after taking the sibling lock.  The lock remains
# valid when runtime is renamed because it lives beside runtime.
[ -d "$RUNTIME" ] && [ ! -L "$RUNTIME" ] || fail ARCHIVE_CREATE_FAILED "runtime changed before archive"
archive_dir=$(mktemp -d "$archive_root/boot.XXXXXX" 2>/dev/null) || fail ARCHIVE_CREATE_FAILED "cannot create unique archive directory"
chmod 700 "$archive_dir" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot protect archive directory"
if ! is_test_mode; then
    archive_dir_owner=$(stat -c '%u' "$archive_dir" 2>/dev/null) || fail ARCHIVE_CREATE_FAILED "cannot inspect archive directory ownership"
    [ "$archive_dir_owner" = 0 ] || fail ARCHIVE_CREATE_FAILED "archive directory must be root-owned"
fi

receipt_tmp=$archive_dir/receipt.tmp
receipt=$archive_dir/receipt
{
    printf 'CURRENT_BOOT_ID=%s\n' "$current_boot"
    printf 'PREVIOUS_BOOT_ID=%s\n' "$PREVIOUS_BOOT"
    printf 'METHOD=%s\n' "$RECOVERY_METHOD"
    printf 'ARCHIVE=%s/runtime\n' "$archive_dir"
} >"$receipt_tmp" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot write archive receipt"
chmod 600 "$receipt_tmp" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot protect archive receipt"
mv "$receipt_tmp" "$receipt" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot finalize archive receipt"

mv "$RUNTIME" "$archive_dir/runtime" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot atomically archive previous runtime"
mkdir "$RUNTIME" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot create fresh runtime"
chmod 700 "$RUNTIME" 2>/dev/null || fail ARCHIVE_CREATE_FAILED "cannot protect fresh runtime"
if ! is_test_mode; then
    fresh_owner=$(stat -c '%u' "$RUNTIME" 2>/dev/null) || fail ARCHIVE_CREATE_FAILED "cannot inspect fresh runtime ownership"
    [ "$fresh_owner" = 0 ] || fail ARCHIVE_CREATE_FAILED "fresh runtime must be root-owned"
fi

emit BOOT_RECOVERY ARCHIVED
emit BOOT_ARCHIVE "$archive_dir/runtime"
emit MESSAGE "previous runtime archived; a fresh private runtime was created"
exit 0
