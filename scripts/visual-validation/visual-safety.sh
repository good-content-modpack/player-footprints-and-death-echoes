# Read-only preflight and bounded wait shared with the isolated visual evidence tests.
require_system_x11_socket() {
  local socket_dir="$1"
  # The desktop/system owns this shared directory. Never create, chmod or follow it here.
  if [[ ! -d "$socket_dir" || -L "$socket_dir" || "$(stat -c '%u:%a' -- "$socket_dir")" != 0:1777 ]]; then
    echo "Unsafe or missing X11 socket directory: $socket_dir (system must provision root-owned mode 1777)" >&2
    return 1
  fi
}

wait_for_visual_exit() {
  local pid="$1" timeout="$2" deadline
  if [[ ! "$timeout" =~ ^[1-9][0-9]{0,2}$ ]] || (( timeout > 180 )); then
    echo 'TRACES_VISUAL_SHUTDOWN_TIMEOUT must be an integer from 1 to 180' >&2
    return 2
  fi
  deadline=$((SECONDS + timeout))
  while kill -0 "$pid" 2>/dev/null; do
    if (( SECONDS >= deadline )); then
      echo 'Visual client did not exit cleanly within the allowed shutdown window' >&2
      return 124
    fi
    sleep 1
  done
  wait "$pid"
}
