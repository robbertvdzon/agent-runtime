#!/usr/bin/env bash
# Eenmalige hostinrichting voor een Agent Runtime-worker op Ubuntu Server.
# Draai als root:  sudo bash setup-host.sh
# Het script is herhaalbaar: een tweede keer draaien verandert niets wat al goed staat.
set -euo pipefail

[[ "$(id -u)" -eq 0 ]] || { echo "Draai dit script met sudo." >&2; exit 1; }

LOGIN_USER="${SUDO_USER:-robbert}"
SERVICE_USER="agentruntime"
# De execution-image draait als user 'agent'. Op Linux moeten de bestanden die de worker
# aan de container geeft van dezelfde UID zijn, anders kan de container ze niet lezen.
SERVICE_UID="${AR_SERVICE_UID:-1001}"
LOG="/home/${LOGIN_USER}/setup-host.log"

exec > >(tee "$LOG") 2>&1
chown "${LOGIN_USER}:" "$LOG" || true

step() { printf '\n=== %s ===\n' "$1"; }
export DEBIAN_FRONTEND=noninteractive

step "Tijdzone"
timedatectl set-timezone Europe/Amsterdam

step "Basispakketten, JDK 21 en Maven"
apt-get update
apt-get install -y ca-certificates curl git jq openjdk-21-jdk-headless maven

step "Docker Engine uit de officiele Docker-repository"
install -m 0755 -d /etc/apt/keyrings
curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
chmod a+r /etc/apt/keyrings/docker.asc
codename="$(. /etc/os-release && echo "${UBUNTU_CODENAME:-$VERSION_CODENAME}")"
cat > /etc/apt/sources.list.d/docker.sources <<EOF
Types: deb
URIs: https://download.docker.com/linux/ubuntu
Suites: ${codename}
Components: stable
Architectures: $(dpkg --print-architecture)
Signed-By: /etc/apt/keyrings/docker.asc
EOF
apt-get update
apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin
systemctl enable --now docker

step "Serviceaccount ${SERVICE_USER} (UID ${SERVICE_UID})"
if id "$SERVICE_USER" >/dev/null 2>&1; then
    current_uid="$(id -u "$SERVICE_USER")"
    [[ "$current_uid" == "$SERVICE_UID" ]] \
        || { echo "${SERVICE_USER} bestaat al met UID ${current_uid}, verwacht ${SERVICE_UID}." >&2; exit 1; }
    echo "${SERVICE_USER} bestaat al."
else
    if getent passwd "$SERVICE_UID" >/dev/null; then
        echo "UID ${SERVICE_UID} is al in gebruik: $(getent passwd "$SERVICE_UID" | cut -d: -f1)." >&2
        exit 1
    fi
    useradd --uid "$SERVICE_UID" --create-home --shell /bin/bash "$SERVICE_USER"
fi
usermod -aG docker "$SERVICE_USER"

# Dezelfde SSH-sleutel als het loginaccount, zodat de worker zonder sudo beheerd kan worden.
# Het account heeft geen wachtwoord: inloggen kan alleen met de sleutel.
if [[ -f "/home/${LOGIN_USER}/.ssh/authorized_keys" ]]; then
    install -d -m 700 -o "$SERVICE_USER" -g "$SERVICE_USER" "/home/${SERVICE_USER}/.ssh"
    install -m 600 -o "$SERVICE_USER" -g "$SERVICE_USER" \
        "/home/${LOGIN_USER}/.ssh/authorized_keys" "/home/${SERVICE_USER}/.ssh/authorized_keys"
fi

# Linger: de user-services van dit account starten bij het opstarten, zonder dat iemand inlogt.
loginctl enable-linger "$SERVICE_USER"

step "Klep dicht zonder sluimeren"
install -d /etc/systemd/logind.conf.d
cat > /etc/systemd/logind.conf.d/50-server-lid.conf <<'EOF'
[Login]
HandleLidSwitch=ignore
HandleLidSwitchExternalPower=ignore
HandleLidSwitchDocked=ignore
EOF
systemctl mask sleep.target suspend.target hibernate.target hybrid-sleep.target
systemctl restart systemd-logind

step "Scherm na vijf minuten uit"
install -d /etc/default/grub.d
cat > /etc/default/grub.d/60-consoleblank.cfg <<'EOF'
GRUB_CMDLINE_LINUX_DEFAULT="${GRUB_CMDLINE_LINUX_DEFAULT:-} consoleblank=300"
EOF
update-grub
TERM=linux setterm --blank 5 --powerdown 5 </dev/tty1 >/dev/tty1 2>/dev/null || true

step "Controle"
docker run --rm hello-world >/dev/null && echo "Docker: werkt ($(docker --version))"
echo "Java: $(/usr/lib/jvm/java-21-openjdk-"$(dpkg --print-architecture)"/bin/java -version 2>&1 | head -1)"
echo "Maven: $(mvn --version 2>/dev/null | head -1)"
echo "Serviceaccount: $(id "$SERVICE_USER")"
echo "Linger: $(loginctl show-user "$SERVICE_USER" -p Linger)"
echo "Tijdzone: $(timedatectl show -p Timezone --value)"
printf '\nKLAAR. Het logboek staat in %s\n' "$LOG"
