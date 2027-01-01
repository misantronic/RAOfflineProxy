#!/bin/sh
set -eu

BASE_DIR="/run/muos/storage/application/RAOfflineProxy"
APP_DIR="${BASE_DIR}/app"
PYGAME_DIR="${BASE_DIR}/pygame"
PYGAME_LIBS_DIR="${BASE_DIR}/pygame.libs"
PYGAME_CE_DIR="${BASE_DIR}/pygame-ce"
DATA_DIR="${BASE_DIR}/data"
LOG_FILE="${DATA_DIR}/launch.log"
PYTHON_STDOUT_FILE="${DATA_DIR}/python-stdout.log"
PYTHON_STDERR_FILE="${DATA_DIR}/python-stderr.log"
FRONTEND_SCRIPT="/opt/muos/script/mux/frontend.sh"
FRONTEND_MARKER="${DATA_DIR}/frontend-restarted"

# muOS 2612 ships python3 only, without the plain python name.
PYTHON="/usr/bin/python"
[ -x "$PYTHON" ] || PYTHON="/usr/bin/python3"

mkdir -p "$DATA_DIR"

# Install icon into every theme (needed for Applications menu). Only run this on
# the menu path: it walks the whole theme tree on the SD card, and doing that in
# the boot hook delays the proxy socket past RetroArch's achievement login when
# muOS is configured to resume content at boot.
_install_icon() {
    ICON_SRC="${BASE_DIR}/raofflineproxy.png"
    [ -f "$ICON_SRC" ] || return 0
    find "/run/muos/storage/theme" \
        -path "*/glyph/muxapp" -type d 2>/dev/null | while read -r THEME_DIR; do
        cp "$ICON_SRC" "${THEME_DIR}/raofflineproxy.png"
    done
}

_python_tag() {
    "$PYTHON" -c 'import sys; print("%d%d" % sys.version_info[:2])' 2>/dev/null || true
}

# mux_launch.sh has stopped the frontend by now. The menu starts it again when it
# closes, but a menu that never got that far would leave a black screen that only
# a reboot fixes.
_restore_frontend() {
    # A menu that failed later on has already started it.
    [ ! -e "$FRONTEND_MARKER" ] || return 0
    printf '%s\n' "menu failed, restarting the muOS frontend" >>"$LOG_FILE"
    unset LD_PRELOAD PYTHONPATH PYTHONSAFEPATH MALLOC_ARENA_MAX RAOFFLINEPROXY_FRONTEND_MARKER
    LD_LIBRARY_PATH="$RAOFFLINEPROXY_SYSTEM_LD_LIBRARY_PATH" \
        setsid -f "$FRONTEND_SCRIPT" appmenu </dev/null >/dev/null 2>&1
}

# The bundled SDL2 has no driver for these screens, so muOS's own SDL2 has to be
# loaded ahead of it. Up to 2606 muOS's stage overlay preload pulls it in; 2612 has
# no overlay anymore.
_run_menu() {
    STATUS=0
    rm -f "$FRONTEND_MARKER"
    export RAOFFLINEPROXY_FRONTEND_MARKER="$FRONTEND_MARKER"
    LD_PRELOAD="${SDL_VERSION_SHIM:+$SDL_VERSION_SHIM }${LD_PRELOAD:-libSDL2-2.0.so.0}" \
        "$PYTHON" -m raofflineproxy.main "$@" >>"$PYTHON_STDOUT_FILE" 2>>"$PYTHON_STDERR_FILE" || STATUS=$?
    if [ "$STATUS" -ne 0 ]; then
        printf '%s\n' "menu exited with status $STATUS" >>"$LOG_FILE"
        _restore_frontend
    fi
    exit "$STATUS"
}

export HOME="/root"
export XDG_CONFIG_HOME="/root/.config"
export RAOFFLINEPROXY_CONFIG_DIR="$DATA_DIR"
export RAOFFLINEPROXY_RETROARCH_CFG="/opt/muos/share/info/config/retroarch.cfg"
# glibc gives every allocating thread its own heap and grows each in 1MB chunks it never
# returns; the proxy runs a thread per connection plus background workers. Measured on a
# 103MB Miyoo Mini: 9 threads held 9 arenas totalling 14.6MB, and capping this cut the
# service from 32MB to 19MB RSS.
export MALLOC_ARENA_MAX=2
export PYTHONPATH="${APP_DIR}:${BASE_DIR}"
# 2612 keeps SDL2 and other shared libraries in a mounted pack that is only reachable
# through the LD_LIBRARY_PATH it sets, so keep that and hand it back to the frontend.
export RAOFFLINEPROXY_SYSTEM_LD_LIBRARY_PATH="${RAOFFLINEPROXY_SYSTEM_LD_LIBRARY_PATH-${LD_LIBRARY_PATH-}}"
export LD_LIBRARY_PATH="${PYGAME_LIBS_DIR}:/usr/lib/gl4es:/opt/muos/frontend/lib:/usr/lib${RAOFFLINEPROXY_SYSTEM_LD_LIBRARY_PATH:+:$RAOFFLINEPROXY_SYSTEM_LD_LIBRARY_PATH}"

cd "$BASE_DIR"

printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "launch.sh args: $*" >>"$LOG_FILE"
if [ "$#" -eq 0 ]; then
    set -- menu-sdl
fi

# Everything not needed to get the proxy port open stays off the boot-reconcile
# path: muOS runs this hook in parallel with launching the last played game, so
# time spent here is time RetroArch can lose its achievement login to a closed
# port.
SDL_VERSION_SHIM=""
if [ "$1" != "boot-reconcile" ]; then
    PYTHON_TAG="$(_python_tag)"
    if [ -f "${PYGAME_CE_DIR}/pygame/base.cpython-${PYTHON_TAG}-aarch64-linux-gnu.so" ]; then
        export PYTHONPATH="${APP_DIR}:${PYGAME_CE_DIR}:${BASE_DIR}"
        # Otherwise the working directory comes first, with the pygame for older Pythons.
        export PYTHONSAFEPATH=1
        SDL_VERSION_SHIM="${BASE_DIR}/lib/libraoffline_sdlversion.so"
    fi
    printf '%s\n' "BASE_DIR=$BASE_DIR" >>"$LOG_FILE"
    printf '%s\n' "PYTHON=$PYTHON" >>"$LOG_FILE"
    printf '%s\n' "PYTHONPATH=$PYTHONPATH" >>"$LOG_FILE"
    printf '%s\n' "LD_LIBRARY_PATH=$LD_LIBRARY_PATH" >>"$LOG_FILE"
    printf 'PYTHON_VERSION=%s\n' "$("$PYTHON" --version 2>&1)" >>"$LOG_FILE"
fi

if [ "$1" = "menu-sdl" ]; then
    _install_icon
    "$PYTHON" -m raofflineproxy.main ensure-boot-hook >/dev/null 2>&1 || true
fi

case "$1" in
    menu-sdl)
        _run_menu "$@"
        ;;
    boot-reconcile | start-proxy)
        exec "$PYTHON" -m raofflineproxy.boot "$@"
        ;;
    *)
        exec "$PYTHON" -m raofflineproxy.main "$@"
        ;;
esac
