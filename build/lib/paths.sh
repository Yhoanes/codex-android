#!/usr/bin/env bash
#
# paths.sh - loads config/*.env and resolves all project, toolchain, and staging paths.
# Supports native Linux/Android hosts as well as Windows Git Bash + Android SDK/JDK.

native_path() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -m "$1"
    else
        printf '%s' "$1"
    fi
}

posix_path() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -u "$1"
    else
        printf '%s' "$1"
    fi
}

load_app_env() {
    local file="$1" line key value
    [ -f "$file" ] || { printf '\n[FATAL] env file not found: %s\n' "$file" >&2; exit 1; }
    while IFS= read -r line || [ -n "$line" ]; do
        line="${line%$'\r'}"
        case "$line" in
            ''|\#*) continue ;;
            *=*) ;;
            *) continue ;;
        esac
        key="${line%%=*}"
        value="${line#*=}"
        key="$(printf '%s' "$key" | tr -d '[:space:]')"
        [ -n "$key" ] || continue
        case "$value" in
            \"*\") value="${value#\"}"; value="${value%\"}" ;;
            \'*\') value="${value#\'}"; value="${value%\'}" ;;
        esac
        export "$key=$value"
    done < "$file"
}

resolve_proj_path() {
    local val="$1"
    case "$val" in
        /*|[A-Za-z]:/*) printf '%s' "$val" ;;
        *)  printf '%s/%s' "$PROJECT" "$val" ;;
    esac
}

detect_host_toolchains() {
    local sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
    if [ -z "$sdk_root" ] && [ -n "${LOCALAPPDATA:-}" ] && [ -d "$(native_path "$LOCALAPPDATA")/Android/Sdk" ]; then
        sdk_root="$(native_path "$LOCALAPPDATA")/Android/Sdk"
    fi
    if [ -n "$sdk_root" ]; then
        sdk_root="$(native_path "$sdk_root")"
        export ANDROID_SDK_ROOT="$sdk_root"
        local bt_dir=""
        if [ -d "$sdk_root/build-tools" ]; then
            bt_dir="$(ls -1d "$sdk_root/build-tools"/* 2>/dev/null | sort -V | tail -n 1 || true)"
        fi
        if [ -n "$bt_dir" ] && [ -d "$bt_dir" ]; then
            export ANDROID_BUILD_TOOLS="$bt_dir"
            export PATH="$(posix_path "$bt_dir"):$PATH"
            if [ -f "$bt_dir/lib/apksigner.jar" ]; then
                export APKSIGNER_JAR="$bt_dir/lib/apksigner.jar"
            fi
        fi
    fi

    if ! command -v javac >/dev/null 2>&1; then
        local jdk_bin=""
        for cand in \
            "/c/Program Files/Microsoft"/jdk-*/bin \
            "/c/Program Files/Eclipse Adoptium"/jdk-*/bin \
            "/c/Program Files/Java"/jdk-*/bin; do
            if [ -x "$cand/javac" ] || [ -x "$cand/javac.exe" ]; then
                jdk_bin="$cand"
                break
            fi
        done
        if [ -n "$jdk_bin" ]; then
            export PATH="$(posix_path "$jdk_bin"):$PATH"
        fi
    fi

    if [ -z "${PYTHON_BIN:-}" ]; then
        for py in python3.14 python3 python; do
            if command -v "$py" >/dev/null 2>&1 && "$py" -c "import sys; assert sys.version_info >= (3, 10)" >/dev/null 2>&1; then
                PYTHON_BIN="$py"
                break
            fi
        done
    fi
    export PYTHON_BIN="${PYTHON_BIN:-python3}"
}

run_apksigner() {
    if [ -n "${APKSIGNER_JAR:-}" ] && [ -f "$APKSIGNER_JAR" ]; then
        java -jar "$APKSIGNER_JAR" "$@"
    elif command -v apksigner >/dev/null 2>&1; then
        apksigner "$@"
    elif command -v apksigner.bat >/dev/null 2>&1; then
        apksigner.bat "$@"
    else
        die "apksigner not found (install Android SDK build-tools)"
    fi
}

setup_paths() {
    detect_host_toolchains

    local cfg="$PROJECT/config"
    [ -d "$cfg" ] || { printf '\n[FATAL] config dir not found: %s\n' "$cfg" >&2; exit 1; }

    set -a
    # shellcheck disable=SC1090
    . "$cfg/paths.env"
    . "$cfg/tools.env"
    set +a
    load_app_env "$cfg/app.env"

    CONFIG_DIR="$cfg"
    CONFIG_APP_ENV="$cfg/app.env"

    CORE_DIR="$(resolve_proj_path "${CORE_DIR:-core}")"
    CORE_ARCHIVE_SRC="$(resolve_proj_path "${CORE_ARCHIVE:-core/codex-core.tar.gz}")"
    WEBVIEW_PAK_SRC="$CORE_DIR/webview-bundle.pak"
    HOST_SRC_DIR="$(resolve_proj_path "${CORE_HOST_DIR:-core/host}")"
    SKILLS_SRC_DIR="$(resolve_proj_path "${CORE_SKILLS_DIR:-core/bundled-skills}")"
    CERTS_DIR="$(resolve_proj_path "${CORE_CERTS_DIR:-core/certs}")"
    SEED_DIR="$(resolve_proj_path "${CORE_SEED_DIR:-core/seed}")"
    TOOLS_SRC_DIR="$(resolve_proj_path "${CORE_TOOLS_DIR:-core/tools}")"

    WEB_DIR="$(resolve_proj_path "${WEB_DIR:-web}")"
    BUS_DIR="$PROJECT/bus"

    ENV_DIR="$(resolve_proj_path "${ENV_DIR:-env}")"
    ENV_DIST="${ENV_DIST:-$ENV_DIR/dist/env}"

    APP_DIR="$PROJECT/app"
    APP_SRC_MAIN="$(resolve_proj_path "${APP_SRC_DIR:-app/src/main}")"
    TOOLS_DIR="$(resolve_proj_path "${TOOLS_DIR:-tools}")"
    BUILD_DIR="$PROJECT/build"
    DIST_DIR="$(resolve_proj_path "${DIST_DIR:-dist}")"

    ANDROID_JAR="${ANDROID_JAR:-$TOOLS_DIR/android.jar}"
    R8_JAR="${R8_JAR:-$TOOLS_DIR/r8.jar}"
    KEYSTORE="$(native_path "${KEYSTORE:-${HOME:-.}/.android/debug.keystore}")"

    BUILD_LIB_DIR="$BUILD_DIR/lib"
    PHASES_DIR="$BUILD_DIR/phases"
    BUILD_TOOLS_DIR="$BUILD_DIR/tools"
    GEN_ANDROID_CONFIG="$BUILD_TOOLS_DIR/gen_android_config.py"

    MANIFEST_XML="$APP_SRC_MAIN/AndroidManifest.xml"
    RES_DIR="$APP_SRC_MAIN/res"
    JAVA_DIR="$APP_SRC_MAIN/java"

    CORE_NAME="codex-host"
    MIN_API="${MIN_API:-28}"
    TARGET_SDK="${TARGET_SDK:-28}"

    STAGE_APK="$BUILD_DIR/apk"
    STAGE_ASSETS="$STAGE_APK/assets"
    RT="$STAGE_ASSETS/runtime"
    STAGED_CORE_ARCHIVE="$STAGE_ASSETS/core-archive/codex-core.tar.gz"
    STAGED_WEBVIEW_PAK="$STAGE_ASSETS/core-archive/webview-bundle.pak"
    GEN_DIR="$BUILD_DIR/gen"
    OBJ_DIR="$BUILD_DIR/obj"
    DEX_DIR="$BUILD_DIR/dex"

    TARGET_MANIFEST="$MANIFEST_XML"
    TARGET_RES="$RES_DIR"
    OUT_APK="$DIST_DIR/Codex-v${VERSION_NAME}.apk"
    OUT_APK_ALIAS="$DIST_DIR/codex.apk"

    export CONFIG_DIR CONFIG_APP_ENV \
        CORE_DIR CORE_ARCHIVE_SRC WEBVIEW_PAK_SRC HOST_SRC_DIR SKILLS_SRC_DIR CERTS_DIR SEED_DIR TOOLS_SRC_DIR \
        APP_DIR APP_SRC_MAIN WEB_DIR BUS_DIR ENV_DIR ENV_DIST \
        TOOLS_DIR BUILD_DIR DIST_DIR \
        ANDROID_JAR R8_JAR KEYSTORE \
        BUILD_LIB_DIR PHASES_DIR BUILD_TOOLS_DIR GEN_ANDROID_CONFIG \
        MANIFEST_XML RES_DIR JAVA_DIR \
        CORE_NAME MIN_API TARGET_SDK \
        STAGE_APK STAGE_ASSETS RT STAGED_CORE_ARCHIVE STAGED_WEBVIEW_PAK GEN_DIR OBJ_DIR DEX_DIR \
        TARGET_MANIFEST TARGET_RES OUT_APK OUT_APK_ALIAS
}
