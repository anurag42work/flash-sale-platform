#!/usr/bin/env bash
# Prepares a fresh Oracle Cloud Ubuntu 24.04 ARM VM for the flash-sale platform (Day 0, step 0.2).
# Explained line by line in docs/deploy/oracle-vm.md. Run ONE part at a time and check it before the next:
#
#   sudo bash bootstrap.sh system                 updates, automatic security updates, timezone, 4 GB swap
#   sudo bash bootstrap.sh ssh                    key-only SSH, no root login, fail2ban
#   sudo bash bootstrap.sh docker                 Docker Engine + compose plugin (official repo), log rotation
#   sudo bash bootstrap.sh firewall               open 80/443 in the VM's own iptables (and keep it after reboot)
#   sudo bash bootstrap.sh nginx <domain>         Nginx with a placeholder page for <domain>
#   sudo bash bootstrap.sh https <domain> [email] Let's Encrypt certificate + HTTP->HTTPS redirect + auto renewal
#                                                 (email optional: account contact only, no expiry mails since 2025)
#   sudo bash bootstrap.sh app                    /opt/flashsale, clone of the repo, empty .env (chmod 600)
#   sudo bash bootstrap.sh grafana [user]         Nginx basic-auth user for /grafana/, random password shown once (4.1)
#   sudo bash bootstrap.sh proxy <domain>         Nginx site from deploy/nginx/flashsale.conf: /api/ -> gateway (Day 3, step 3.1)
#   sudo bash bootstrap.sh check [domain]         OK / FAIL for every part
#
# Every part can be run again safely (it checks before it changes something).
set -euo pipefail

TIMEZONE=${TIMEZONE:-Asia/Kolkata}
SWAP_SIZE=${SWAP_SIZE:-4G}
APP_USER=${APP_USER:-ubuntu}
APP_DIR=/opt/flashsale
REPO_URL=${REPO_URL:-https://github.com/anurag42work/flash-sale-platform.git}
GRAFANA_HTPASSWD=/etc/nginx/flashsale-grafana.htpasswd

log() { printf '\n==> %s\n' "$*"; }
die() { printf '\nERROR: %s\n' "$*" >&2; exit 1; }

require_root() {
  [ "$(id -u)" -eq 0 ] || die "run with sudo: sudo bash $0 $*"
}

valid_domain() {
  [[ "$1" =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]]
}

# ---------------------------------------------------------------------------------------------------------------
part_system() {
  log "Updating package lists and installing all updates (can take a few minutes)"
  apt-get update
  DEBIAN_FRONTEND=noninteractive apt-get -y upgrade

  log "Installing basic tools and automatic security updates"
  DEBIAN_FRONTEND=noninteractive apt-get install -y ca-certificates curl gnupg git unattended-upgrades
  # Turn on the daily "install security updates" job.
  cat > /etc/apt/apt.conf.d/20auto-upgrades <<'EOF'
APT::Periodic::Update-Package-Lists "1";
APT::Periodic::Unattended-Upgrade "1";
EOF

  log "Setting the timezone to $TIMEZONE"
  timedatectl set-timezone "$TIMEZONE"

  if swapon --show=NAME --noheadings | grep -qx /swapfile; then
    log "Swap file already active"
  else
    log "Creating a $SWAP_SIZE swap file (safety net when a Maven build or a JVM spikes in memory)"
    [ -f /swapfile ] || fallocate -l "$SWAP_SIZE" /swapfile
    chmod 600 /swapfile
    mkswap /swapfile
    swapon /swapfile
  fi
  grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
  # Use swap only when RAM is really short (default 60 swaps far too eagerly for a server).
  echo 'vm.swappiness=10' > /etc/sysctl.d/99-flashsale.conf
  sysctl -q -p /etc/sysctl.d/99-flashsale.conf

  log "system: done. If it says a reboot is required (/var/run/reboot-required exists): sudo reboot"
}

# ---------------------------------------------------------------------------------------------------------------
part_ssh() {
  local keys="/home/$APP_USER/.ssh/authorized_keys"
  # Safety first: never switch off passwords unless a key can log in.
  [ -s "$keys" ] || die "$keys is empty: SSH key login is not set up, refusing to disable passwords"

  log "SSH: key-only login, no root login"
  # 00- so it is read first: in sshd the FIRST value of a setting wins, and the image has its own files
  # in sshd_config.d (e.g. 60-cloudimg-settings.conf).
  cat > /etc/ssh/sshd_config.d/00-flashsale.conf <<'EOF'
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
PubkeyAuthentication yes
MaxAuthTries 3
EOF
  sshd -t || die "the SSH config is invalid; nothing was restarted"
  systemctl restart ssh

  log "fail2ban: ban an IP for 1 h after 5 failed SSH logins within 10 min"
  DEBIAN_FRONTEND=noninteractive apt-get install -y fail2ban
  cat > /etc/fail2ban/jail.local <<'EOF'
[sshd]
enabled  = true
backend  = systemd
maxretry = 5
findtime = 10m
bantime  = 1h
EOF
  systemctl enable --now fail2ban
  systemctl restart fail2ban

  log "ssh: done. KEEP THIS SESSION OPEN and test a new login from a second PowerShell window first."
}

# ---------------------------------------------------------------------------------------------------------------
part_docker() {
  if command -v docker >/dev/null && docker compose version >/dev/null 2>&1; then
    log "Docker and the compose plugin are already installed"
  else
    log "Adding Docker's official apt repository (signed with Docker's key)"
    install -m 0755 -d /etc/apt/keyrings
    curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
    chmod a+r /etc/apt/keyrings/docker.asc
    # shellcheck disable=SC1091
    echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
      > /etc/apt/sources.list.d/docker.list
    apt-get update

    log "Installing Docker Engine, buildx and the compose plugin"
    DEBIAN_FRONTEND=noninteractive apt-get install -y \
      docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
  fi

  log "Container logs: at most 3 files of 10 MB per container (the default never deletes, the disk fills up)"
  mkdir -p /etc/docker
  cat > /etc/docker/daemon.json <<'EOF'
{
  "log-driver": "json-file",
  "log-opts": { "max-size": "10m", "max-file": "3" }
}
EOF
  systemctl enable docker
  systemctl restart docker

  log "Letting $APP_USER run docker without sudo (the docker group is root-equivalent: only for this user)"
  usermod -aG docker "$APP_USER"

  log "docker: done. Log out and in again (exit, ssh ...) so the group change applies."
}

# ---------------------------------------------------------------------------------------------------------------
part_firewall() {
  # Oracle's Ubuntu images ship iptables rules that end the INPUT chain with "REJECT all". A port must be allowed
  # BEFORE that rule, or the security list in the console is not enough.
  if ! dpkg -s iptables-persistent >/dev/null 2>&1; then
    log "Installing iptables-persistent (saves rules across reboots)"
    echo 'iptables-persistent iptables-persistent/autosave_v4 boolean true' | debconf-set-selections
    echo 'iptables-persistent iptables-persistent/autosave_v6 boolean true' | debconf-set-selections
    DEBIAN_FRONTEND=noninteractive apt-get install -y iptables-persistent
  fi

  local port
  for port in 80 443; do
    if iptables -C INPUT -p tcp -m state --state NEW --dport "$port" -j ACCEPT 2>/dev/null; then
      log "Port $port already open"
      continue
    fi
    local reject
    reject=$(iptables -L INPUT --line-numbers -n | awk '$2 == "REJECT" { print $1; exit }')
    if [ -n "$reject" ]; then
      log "Opening port $port (inserted at position $reject, before the REJECT rule)"
      iptables -I INPUT "$reject" -p tcp -m state --state NEW --dport "$port" -j ACCEPT
    else
      log "Opening port $port (no REJECT rule found, appended)"
      iptables -A INPUT -p tcp -m state --state NEW --dport "$port" -j ACCEPT
    fi
  done

  log "Saving the rules to /etc/iptables/rules.v4"
  netfilter-persistent save

  log "firewall: done. INPUT chain now:"
  iptables -L INPUT -n --line-numbers
  echo
  echo "Note: ports PUBLISHED by Docker skip these INPUT rules. That's why compose only ever publishes on 127.0.0.1."
}

# ---------------------------------------------------------------------------------------------------------------
part_nginx() {
  local domain=${1:-}
  [ -n "$domain" ] || die "usage: sudo bash $0 nginx <your-name>.duckdns.org"
  valid_domain "$domain" || die "'$domain' doesn't look like a domain name (lower case, e.g. my-shop.duckdns.org)"

  log "Installing Nginx"
  DEBIAN_FRONTEND=noninteractive apt-get install -y nginx

  log "Placeholder page (served for everything except /api/ once the proxy part has run)"
  mkdir -p /var/www/flashsale
  cat > /var/www/flashsale/index.html <<'EOF'
<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>Flash-sale platform</title></head>
<body><h1>Flash-sale platform</h1><p>The API is at <code>/api/</code> (e.g. <code>/api/products</code>).</p></body></html>
EOF

  if grep -qE 'managed by Certbot|flashsale_gateway' /etc/nginx/sites-available/flashsale 2>/dev/null; then
    log "The site already has its HTTPS settings (certbot or the proxy part): not overwriting it"
    nginx -t && systemctl reload nginx
    return
  fi

  log "Nginx site for $domain"
  cat > /etc/nginx/sites-available/flashsale <<EOF
server {
    listen 80;
    listen [::]:80;
    server_name $domain;
    root /var/www/flashsale;
    index index.html;
    server_tokens off;
    location / {
        try_files \$uri \$uri/ =404;
    }
}
EOF
  ln -sf /etc/nginx/sites-available/flashsale /etc/nginx/sites-enabled/flashsale
  rm -f /etc/nginx/sites-enabled/default
  nginx -t || die "the Nginx config is invalid"
  systemctl enable nginx
  systemctl reload nginx

  log "nginx: done. Open http://$domain in your browser: you should see the placeholder page."
}

# ---------------------------------------------------------------------------------------------------------------
part_https() {
  local domain=${1:-} email=${2:-}
  [ -n "$domain" ] || die "usage: sudo bash $0 https <your-name>.duckdns.org [email]"
  valid_domain "$domain" || die "'$domain' doesn't look like a domain name"
  [ -f /etc/nginx/sites-enabled/flashsale ] || die "run the nginx part first"

  log "DNS check: $domain should point to this VM's public IP (the one you SSH to)"
  getent ahostsv4 "$domain" | awk '{ print "  resolves to " $1; exit }' || die "$domain does not resolve (check DuckDNS)"

  log "Installing certbot with the Nginx plugin"
  DEBIAN_FRONTEND=noninteractive apt-get install -y certbot python3-certbot-nginx

  local contact=(--register-unsafely-without-email)
  [ -n "$email" ] && contact=(-m "$email")
  log "Requesting a Let's Encrypt certificate for $domain (Let's Encrypt connects to port 80 to verify)"
  certbot --nginx -d "$domain" --non-interactive --agree-tos --redirect "${contact[@]}"

  log "Testing automatic renewal (certificates last 90 days; the certbot timer renews them)"
  certbot renew --dry-run
  systemctl list-timers --no-pager | grep -i certbot || echo "  (no certbot timer found: see the runbook)"

  log "https: done. Open https://$domain: padlock, placeholder page. http:// redirects to https://."
}

# ---------------------------------------------------------------------------------------------------------------
part_grafana() {
  local user=${1:-flashsale}
  [[ "$user" =~ ^[a-z][a-z0-9_-]{0,31}$ ]] || die "user name: lowercase letters, digits, - and _ (max 32)"
  command -v openssl >/dev/null || die "openssl not found"
  [ -d /etc/nginx ] || die "Nginx is not installed: run sudo bash $0 nginx <domain> first"

  if [ -f "$GRAFANA_HTPASSWD" ]; then
    log "$GRAFANA_HTPASSWD exists: replacing it (new password; the old one stops working)"
  fi
  # 24 random characters from 18 random bytes: far beyond any brute force over HTTPS.
  local password hash
  password=$(openssl rand -base64 18)
  # SHA-512 crypt ($6$...), which Nginx checks with the system's crypt(). The password goes in on stdin, never as
  # an argument (arguments are visible to every user in `ps`).
  hash=$(printf '%s\n' "$password" | openssl passwd -6 -stdin)

  # Only root writes it, only Nginx (www-data) reads it.
  install -m 640 -o root -g www-data /dev/null "$GRAFANA_HTPASSWD"
  printf '%s:%s\n' "$user" "$hash" > "$GRAFANA_HTPASSWD"

  log "grafana: done. Nginx basic-auth login for https://<domain>/grafana/ (shown ONCE, store it in your password manager):"
  printf '\n    user:     %s\n    password: %s\n\n' "$user" "$password"
  echo "Then Grafana's own login: admin / GRAFANA_ADMIN_PASSWORD from $APP_DIR/.env."
  echo "Next (once, or after a change to deploy/nginx/flashsale.conf): sudo bash $0 proxy <domain>"
}

part_proxy() {
  local domain=${1:-}
  [ -n "$domain" ] || die "usage: sudo bash $0 proxy <your-name>.duckdns.org"
  valid_domain "$domain" || die "'$domain' doesn't look like a domain name"
  [ -f "/etc/letsencrypt/live/$domain/fullchain.pem" ] || die "no certificate for $domain: run the https part first"
  local conf
  conf="$(cd "$(dirname "$0")/../.." && pwd)/deploy/nginx/flashsale.conf"
  [ -f "$conf" ] || die "$conf not found (run this script from the repo clone, e.g. $APP_DIR/src)"

  # The site protects /grafana/ with this file (step 4.1); without it Nginx would answer 500 there.
  [ -f "$GRAFANA_HTPASSWD" ] || die "$GRAFANA_HTPASSWD not found: run sudo bash $0 grafana first"

  local site=/etc/nginx/sites-available/flashsale
  if [ -f "$site" ] && ! grep -q flashsale_gateway "$site"; then
    log "Keeping the certbot-managed site as $site.before-proxy (to undo: copy it back, reload Nginx)"
    cp "$site" "$site.before-proxy"
  fi
  # The site that is live now, to put back if the new one is invalid (also when re-running after a config change).
  [ -f "$site" ] && cp "$site" "$site.previous"

  log "Nginx site for $domain from deploy/nginx/flashsale.conf: /api/, /actuator/health -> 127.0.0.1:8080, /grafana/ -> 127.0.0.1:3000"
  sed "s/__DOMAIN__/$domain/g" "$conf" > "$site.new"
  mv "$site.new" "$site"
  ln -sf "$site" /etc/nginx/sites-enabled/flashsale
  if ! nginx -t; then
    if [ -f "$site.previous" ]; then cp "$site.previous" "$site"; else rm -f "$site"; fi
    die "the new Nginx config is invalid: the previous one is back in place"
  fi
  systemctl reload nginx

  log "Renewal still works with the new site?"
  certbot renew --dry-run

  log "proxy: done. With the stack running: curl https://$domain/actuator/health -> {\"status\":\"UP\"}"
}

# ---------------------------------------------------------------------------------------------------------------
part_app() {
  log "Creating $APP_DIR (owned by $APP_USER)"
  mkdir -p "$APP_DIR"
  chown "$APP_USER:$APP_USER" "$APP_DIR"

  if [ -d "$APP_DIR/src/.git" ]; then
    log "Repo already cloned: updating it (fast-forward only)"
    sudo -u "$APP_USER" git -C "$APP_DIR/src" pull --ff-only
  else
    log "Cloning $REPO_URL (public repo: HTTPS, no key needed)"
    sudo -u "$APP_USER" git clone "$REPO_URL" "$APP_DIR/src"
  fi

  if [ -f "$APP_DIR/.env" ]; then
    log "$APP_DIR/.env already exists: left as it is"
  else
    log "Creating an empty $APP_DIR/.env (secrets go here by hand, never into git)"
    install -m 600 -o "$APP_USER" -g "$APP_USER" /dev/null "$APP_DIR/.env"
  fi
  chmod 600 "$APP_DIR/.env"

  log "app: done. Layout:"
  ls -la "$APP_DIR"
}

# ---------------------------------------------------------------------------------------------------------------
part_check() {
  local domain=${1:-} fails=0
  ok()   { printf '  OK    %s\n' "$1"; }
  fail() { printf '  FAIL  %s\n' "$1"; fails=$((fails + 1)); }
  check() { local name=$1; shift; if "$@" >/dev/null 2>&1; then ok "$name"; else fail "$name"; fi; }

  echo "system"
  check "swap active"                       sh -c 'swapon --show=NAME --noheadings | grep -qx /swapfile'
  check "timezone is $TIMEZONE"             sh -c "timedatectl show -p Timezone --value | grep -qx '$TIMEZONE'"
  check "automatic security updates on"     grep -q 'Unattended-Upgrade "1"' /etc/apt/apt.conf.d/20auto-upgrades
  echo "ssh"
  check "password login off"                sh -c 'sshd -T | grep -qx "passwordauthentication no"'
  check "root login off"                    sh -c 'sshd -T | grep -qx "permitrootlogin no"'
  check "fail2ban watching sshd"            fail2ban-client status sshd
  echo "docker"
  check "docker engine running"             docker info
  check "docker compose plugin"             docker compose version
  check "$APP_USER in the docker group"     sh -c "id -nG '$APP_USER' | tr ' ' '\n' | grep -qx docker"
  check "hello-world container runs"        sudo -u "$APP_USER" docker run --rm hello-world
  echo "firewall"
  check "port 80 allowed"                   iptables -C INPUT -p tcp -m state --state NEW --dport 80 -j ACCEPT
  check "port 443 allowed"                  iptables -C INPUT -p tcp -m state --state NEW --dport 443 -j ACCEPT
  check "rules saved for reboot"            sh -c 'grep -q -- "--dport 443" /etc/iptables/rules.v4'
  echo "nginx / https"
  check "nginx running"                     systemctl is-active --quiet nginx
  check "placeholder served locally"        sh -c 'curl -s http://localhost/ -H "Host: '"${domain:-localhost}"'" -o /dev/null -w "%{http_code}" | grep -Eq "^(200|301)$"'
  if [ -n "$domain" ]; then
    check "https://$domain answers with a valid certificate" curl -fsS -o /dev/null "https://$domain/"
    check "http:// redirects to https://"   sh -c 'curl -s -o /dev/null -w "%{http_code}" "http://'"$domain"'/" | grep -qx 301'
    check "certificate renewal scheduled"   sh -c 'systemctl list-timers --no-pager | grep -qi certbot'
    if grep -q flashsale_gateway /etc/nginx/sites-available/flashsale 2>/dev/null; then
      check "proxy: https://$domain/actuator/health is UP" sh -c 'curl -fsS "https://'"$domain"'/actuator/health" | grep -q "\"UP\""'
      check "proxy: /actuator/env is NOT proxied (404)" sh -c 'curl -s -o /dev/null -w "%{http_code}" "https://'"$domain"'/actuator/env" | grep -qx 404'
      if grep -q "location /grafana/" /etc/nginx/sites-available/flashsale; then
        # shellcheck disable=SC2016  # $1 is meant for the inner sh: the value is passed as an argument, not pasted in
        check "grafana: basic-auth file is root:www-data 640" \
          sh -c '[ "$(stat -c %U:%G:%a "$1")" = root:www-data:640 ]' _ "$GRAFANA_HTPASSWD"
        # shellcheck disable=SC2016  # same: $1 is the domain, passed as an argument
        check "grafana: /grafana/ asks for a password (401)" \
          sh -c 'curl -s -o /dev/null -w "%{http_code}" "https://$1/grafana/" | grep -qx 401' _ "$domain"
      fi
    else
      echo "  SKIP  proxy checks (run: sudo bash $0 proxy <domain>)"
    fi
  else
    echo "  SKIP  https checks (run: sudo bash $0 check <domain>)"
  fi
  echo "app"
  check "repo cloned in $APP_DIR/src"       test -d "$APP_DIR/src/.git"
  check "$APP_DIR/.env is private (600)"    sh -c "[ \"\$(stat -c %a '$APP_DIR/.env')\" = 600 ]"

  echo
  if [ "$fails" -eq 0 ]; then echo "All checks passed."; else echo "$fails check(s) failed: see docs/deploy/oracle-vm.md"; exit 1; fi
}

# ---------------------------------------------------------------------------------------------------------------
part=${1:-}
[ -n "$part" ] || { sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }
require_root "$@"
shift
case "$part" in
  system)   part_system ;;
  ssh)      part_ssh ;;
  docker)   part_docker ;;
  firewall) part_firewall ;;
  nginx)    part_nginx "$@" ;;
  https)    part_https "$@" ;;
  grafana)  part_grafana "$@" ;;
  proxy)    part_proxy "$@" ;;
  app)      part_app ;;
  check)    part_check "$@" ;;
  *)        die "unknown part '$part' (system | ssh | docker | firewall | nginx | https | grafana | proxy | app | check)" ;;
esac
