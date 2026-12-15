#!/usr/bin/env bash
# Linux-tegenhanger van deploy/macos/install-worker-launch-agent.sh: de worker draait als
# systemd-user-service onder het account dat dit script uitvoert.

set -euo pipefail

readonly UNIT="agent-runtime-worker.service"
readonly SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
readonly REPOSITORY_ROOT="$(cd -- "$SCRIPT_DIR/../.." && pwd -P)"
readonly TEMPLATE="$SCRIPT_DIR/$UNIT.template"
readonly TARGET="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user/$UNIT"
readonly LOG_DIRECTORY="$REPOSITORY_ROOT/work/logs"
readonly STDOUT_PATH="$LOG_DIRECTORY/worker.log"
readonly STDERR_PATH="$LOG_DIRECTORY/worker-error.log"
source "$SCRIPT_DIR/../macos/immutable-worker-jar.sh"

# Zonder loginsessie (bijvoorbeeld via sudo -u) kent de shell de user-manager nog niet.
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"

usage() {
    printf 'Gebruik: %s check|install|uninstall\n' "$0"
    printf '  check      controleert de configuratie zonder de actieve service te wijzigen\n'
    printf '  install    installeert of vervangt de systemd-user-service en start de worker\n'
    printf '  uninstall  stopt de service en verwijdert alleen de geïnstalleerde unit\n'
}

fail() {
    printf 'Fout: %s\n' "$1" >&2
    exit 1
}

trim() {
    local value="$1"
    value="${value#"${value%%[![:space:]]*}"}"
    value="${value%"${value##*[![:space:]]}"}"
    printf '%s' "$value"
}

read_config_value() {
    local requested_key="$1"
    local value=""
    local file raw_line line key candidate

    for file in "$REPOSITORY_ROOT/properties.default.env" "$REPOSITORY_ROOT/properties.env"; do
        [[ -f "$file" ]] || continue
        while IFS= read -r raw_line || [[ -n "$raw_line" ]]; do
            line="$(trim "$raw_line")"
            [[ -n "$line" && "${line:0:1}" != "#" && "$line" == *"="* ]] || continue
            key="$(trim "${line%%=*}")"
            [[ "$key" == "$requested_key" ]] || continue
            candidate="$(trim "${line#*=}")"
            if [[ "${candidate:0:1}" == '"' && "${candidate: -1}" == '"' ]] ||
               [[ "${candidate:0:1}" == "'" && "${candidate: -1}" == "'" ]]; then
                candidate="${candidate:1:${#candidate}-2}"
            fi
            value="$candidate"
        done < "$file"
    done

    candidate="$(printenv "$requested_key" 2>/dev/null || true)"
    [[ -z "$candidate" ]] || value="$candidate"
    printf '%s' "$value"
}

require_owner_only_file() {
    local file="$1"
    [[ -f "$file" && ! -L "$file" ]] || fail "$file moet een regulier bestand zijn en mag geen symlink zijn."
    local mode
    mode="$(stat -c '%a' "$file")"
    [[ "$mode" == "600" ]] || fail "$file moet mode 0600 hebben; huidig: $mode. Voer uit: chmod 600 '$file'"
}

find_worker_jar() {
    local candidates=()
    local candidate
    shopt -s nullglob
    for candidate in "$REPOSITORY_ROOT"/agent-runtime-worker/target/agent-runtime-worker-*.jar; do
        case "$candidate" in
            *-sources.jar|*-javadoc.jar|*.original) continue ;;
        esac
        candidates+=("$candidate")
    done
    shopt -u nullglob
    [[ ${#candidates[@]} -eq 1 ]] || fail "verwacht precies één gebouwde worker-JAR. Voer eerst 'mvn -B --no-transfer-progress -pl agent-runtime-worker -am clean package' uit."
    printf '%s' "${candidates[0]}"
}

find_java() {
    local candidate
    shopt -s nullglob
    for candidate in /usr/lib/jvm/java-21-openjdk-*/bin/java /usr/lib/jvm/temurin-21-*/bin/java; do
        if [[ -x "$candidate" ]]; then
            shopt -u nullglob
            printf '%s' "$candidate"
            return
        fi
    done
    shopt -u nullglob
    fail "JDK 21 ontbreekt. Installeer openjdk-21-jdk-headless."
}

validate_provider_credentials() {
    local configured=0
    local codex_directory claude_directory claude_oauth_token claude_state
    codex_directory="$(read_config_value AR_CODEX_CREDENTIALS_DIR)"
    claude_directory="$(read_config_value AR_CLAUDE_CREDENTIALS_DIR)"
    claude_oauth_token="$(read_config_value AR_CLAUDE_OAUTH_TOKEN)"

    if [[ -n "$codex_directory" ]]; then
        [[ "$codex_directory" == /* ]] || fail "AR_CODEX_CREDENTIALS_DIR moet een absoluut pad zijn; gebruik geen ~ of \$HOME."
        [[ -d "$codex_directory" ]] || fail "Codex-credentialmap bestaat niet: $codex_directory"
        require_owner_only_file "$codex_directory/auth.json"
        configured=1
    fi

    if [[ -n "$claude_oauth_token" ]]; then
        configured=1
    elif [[ -n "$claude_directory" ]]; then
        [[ "$claude_directory" == /* ]] || fail "AR_CLAUDE_CREDENTIALS_DIR moet een absoluut pad zijn; gebruik geen ~ of \$HOME."
        [[ -d "$claude_directory" ]] || fail "Claude-credentialmap bestaat niet: $claude_directory"
        require_owner_only_file "$claude_directory/.credentials.json"
        claude_state="$(cd -- "$claude_directory/.." && pwd -P)/.claude.json"
        require_owner_only_file "$claude_state"
        configured=1
    fi

    if [[ -n "$(read_config_value AR_MISTRAL_API_KEY)" ]]; then configured=1; fi
    if [[ -n "$(read_config_value AR_OLLAMA_MODELS)" ]]; then configured=1; fi

    [[ "$configured" -eq 1 ]] || fail "configureer ten minste AR_CODEX_CREDENTIALS_DIR, AR_CLAUDE_OAUTH_TOKEN of AR_CLAUDE_CREDENTIALS_DIR of AR_MISTRAL_API_KEY of AR_OLLAMA_MODELS in properties.env."
}

# Docker Desktop op macOS verbergt bestandseigenaren voor de container; Docker Engine op Linux
# doet dat niet. De worker schrijft secrets en werkmappen owner-only weg, dus de container-user
# moet dezelfde UID hebben als het account waaronder de worker draait.
validate_execution_image() {
    local execution_image="$1"
    local image_uid
    image_uid="$(docker run --rm --pull always --entrypoint id "$execution_image" -u 2>/dev/null)" ||
        fail "execution-image start niet op dit platform ($(uname -m)): $execution_image"
    [[ "$image_uid" == "$(id -u)" ]] ||
        fail "de container draait als UID $image_uid, dit account heeft UID $(id -u). Draai de worker onder een account met UID $image_uid."
}

render_unit() {
    local destination="$1" java_bin="$2" worker_jar="$3"
    local content
    content="$(<"$TEMPLATE")"
    content="${content//__REPOSITORY_ROOT__/$REPOSITORY_ROOT}"
    content="${content//__JAVA_BIN__/$java_bin}"
    content="${content//__WORKER_JAR__/$worker_jar}"
    content="${content//__STDOUT_PATH__/$STDOUT_PATH}"
    content="${content//__STDERR_PATH__/$STDERR_PATH}"
    printf '%s\n' "$content" > "$destination"
}

# Zet het pad van Java en van de gebouwde JAR in JAVA_BIN en BUILT_JAR.
preflight() {
    [[ "$(uname -s)" == "Linux" ]] || fail "deze installer is alleen voor Linux."
    [[ -f "$TEMPLATE" ]] || fail "unit-template ontbreekt: $TEMPLATE"
    [[ "$REPOSITORY_ROOT" != *[[:space:]]* ]] || fail "het pad van de checkout mag geen spaties bevatten: $REPOSITORY_ROOT"
    require_owner_only_file "$REPOSITORY_ROOT/properties.env"
    if [[ -e "$REPOSITORY_ROOT/project-credentials.env" ]]; then
        require_owner_only_file "$REPOSITORY_ROOT/project-credentials.env"
    fi
    [[ -n "$(read_config_value AR_SERVER_URL)" ]] || fail "AR_SERVER_URL ontbreekt."
    [[ -n "$(read_config_value AR_WORKER_TOKEN)" ]] || fail "AR_WORKER_TOKEN ontbreekt in properties.env."
    validate_provider_credentials

    command -v docker >/dev/null || fail "Docker ontbreekt. Draai eerst deploy/linux/setup-host.sh."
    docker info >/dev/null 2>&1 || fail "Docker is niet bereikbaar. Draait de daemon en zit dit account in de groep docker?"
    local execution_image
    execution_image="$(read_config_value AR_EXECUTION_IMAGE)"
    [[ -n "$execution_image" ]] || fail "AR_EXECUTION_IMAGE ontbreekt."
    validate_execution_image "$execution_image"

    systemctl --user show-environment >/dev/null 2>&1 ||
        fail "de systemd-user-manager is niet bereikbaar. Log in via SSH als dit account of zet linger aan."
    [[ "$(loginctl show-user "$(id -un)" -p Linger --value 2>/dev/null)" == "yes" ]] ||
        fail "linger staat uit, dus de worker start niet bij het opstarten. Voer uit: sudo loginctl enable-linger $(id -un)"

    JAVA_BIN="$(find_java)"
    BUILT_JAR="$(find_worker_jar)"
    mkdir -p "$LOG_DIRECTORY"
}

action="${1:-}"
[[ $# -eq 1 ]] || { usage >&2; exit 2; }

case "$action" in
    check)
        preflight
        temporary_unit="$(mktemp --suffix=.service)"
        trap 'rm -f "$temporary_unit"' EXIT
        render_unit "$temporary_unit" "$JAVA_BIN" "$BUILT_JAR"
        printf 'Configuratie is geldig. De actieve service is niet gewijzigd.\n'
        ;;
    install)
        preflight
        installed_jar="$(stage_worker_jar "$BUILT_JAR" "$REPOSITORY_ROOT/work/installed-worker")"
        temporary_unit="$(mktemp --suffix=.service)"
        trap 'rm -f "$temporary_unit"' EXIT
        render_unit "$temporary_unit" "$JAVA_BIN" "$installed_jar"
        mkdir -p "$(dirname -- "$TARGET")"
        install -m 0644 "$temporary_unit" "$TARGET"
        systemctl --user daemon-reload
        systemctl --user enable --quiet "$UNIT"
        systemctl --user restart "$UNIT"
        printf 'Worker geïnstalleerd en gestart. Status: systemctl --user status %s\n' "$UNIT"
        printf 'Logs: tail -F %q %q\n' "$STDOUT_PATH" "$STDERR_PATH"
        ;;
    uninstall)
        [[ "$(uname -s)" == "Linux" ]] || fail "deze installer is alleen voor Linux."
        if systemctl --user list-unit-files "$UNIT" >/dev/null 2>&1; then
            systemctl --user disable --now "$UNIT" >/dev/null 2>&1 || true
            systemctl --user reset-failed "$UNIT" >/dev/null 2>&1 || true
        fi
        if [[ -f "$TARGET" ]]; then
            rm "$TARGET"
            systemctl --user daemon-reload
            printf 'Service gestopt en unit verwijderd: %s\n' "$TARGET"
        else
            printf 'Service was niet geïnstalleerd.\n'
        fi
        ;;
    *)
        usage >&2
        exit 2
        ;;
esac
