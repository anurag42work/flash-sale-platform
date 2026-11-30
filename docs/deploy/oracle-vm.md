# Oracle Cloud VM runbook (Day 0)

How to turn a fresh **Oracle Cloud Always Free** VM (Ampere A1, Ubuntu 24.04 aarch64, 2 OCPU / 12 GB) into the host
for the flash-sale platform. You run every command yourself over SSH. The script is
[`scripts/vm/bootstrap.sh`](../../scripts/vm/bootstrap.sh); this page explains what each part does, what you should
see, and what to do when it fails.

**End state (Day 0 done):** `ssh` works with your key only, `docker run --rm hello-world` works, and
`https://<your-name>.duckdns.org` shows a placeholder page with a valid certificate.

Placeholders below: `<IP>` = the VM's public IP, `<DOMAIN>` = your DuckDNS name (e.g. `my-shop.duckdns.org`).
Never commit or paste either into chat logs that become public, and never share the private key.

## 0. Before you start (Oracle console, step 0.1)
- [ ] The instance is Ubuntu 24.04 **aarch64**, shape VM.Standard.A1.Flex, with a public IPv4.
- [ ] VCN → Security Lists → ingress rules for TCP **80** and **443** from `0.0.0.0/0` (22 is there by default).
      Nothing else (no 5432, 6379, 9092, 3000).
- [ ] `ssh -i $env:USERPROFILE\.ssh\oracle-vm.key ubuntu@<IP>` logs you in.
- [ ] DuckDNS: `<DOMAIN>` points to `<IP>`. Check from PowerShell: `Resolve-DnsName <DOMAIN>` shows `<IP>`.

The public IP stays the same while the instance exists (also across reboots and stop/start). If you ever delete
and recreate the VM, update DuckDNS.

## 1. Copy the script to the VM
From the project folder on your laptop (PowerShell):
```powershell
scp -i $env:USERPROFILE\.ssh\oracle-vm.key scripts\vm\bootstrap.sh ubuntu@<IP>:~/
ssh -i $env:USERPROFILE\.ssh\oracle-vm.key ubuntu@<IP>
```
On the VM:
```bash
ls -l ~/bootstrap.sh          # the file is there
sudo bash ~/bootstrap.sh      # without a part: prints the list of parts
```
- `scp` copies a file over SSH, using the same key.
- `sudo bash file` runs the script as root (it installs packages and changes system files). The script refuses to
  run without sudo.

Run the parts **in this order**, one at a time. Each one ends with a `done` line. If a part fails, copy the last
~30 lines of output into Claude Code. Every part can be run again safely.

## 2. `system`: updates, security updates, timezone, swap
```bash
sudo bash ~/bootstrap.sh system
```
What it does:
| Command | Why |
|---|---|
| `apt-get update` / `apt-get -y upgrade` | Fresh images are weeks old; install all pending updates first |
| install `ca-certificates curl gnupg git unattended-upgrades` | Tools the next parts need; `unattended-upgrades` installs security fixes every day by itself |
| write `/etc/apt/apt.conf.d/20auto-upgrades` | Switches that daily job on (refresh package lists + install security updates) |
| `timedatectl set-timezone Asia/Kolkata` | Log times match your clock (override: `sudo TIMEZONE=Europe/Berlin bash ...`) |
| `fallocate -l 4G /swapfile`, `mkswap`, `swapon`, line in `/etc/fstab` | 4 GB of disk used as overflow memory. A Maven build or a JVM spike then slows down instead of being killed. `/etc/fstab` turns it on again after a reboot |
| `vm.swappiness=10` | Use swap only when RAM is really short (the default 60 swaps too eagerly for a server) |

Check: `free -h` shows `Swap: 4.0Gi`. If the update installed a new kernel, `/var/run/reboot-required` exists:
run `sudo reboot`, wait ~1 minute, SSH in again.

## 3. `ssh`: key-only login, no root, fail2ban
```bash
sudo bash ~/bootstrap.sh ssh
```
| What | Why |
|---|---|
| Check that `~/.ssh/authorized_keys` isn't empty | Safety: never switch off passwords unless a key can log in |
| `/etc/ssh/sshd_config.d/00-flashsale.conf`: `PasswordAuthentication no`, `KbdInteractiveAuthentication no`, `PermitRootLogin no`, `MaxAuthTries 3` | Bots try passwords on every public IP within minutes. With key-only login there's nothing to guess. Named `00-` because in sshd the **first** value of a setting wins, and the image has its own files there |
| `sshd -t` before `systemctl restart ssh` | Tests the config; a broken config is never applied (that's how people lock themselves out) |
| `fail2ban` with `[sshd] maxretry 5, findtime 10m, bantime 1h, backend systemd` | Blocks an IP for 1 hour after 5 failed logins in 10 minutes: less noise, fewer attempts |

**Important:** keep your current SSH window open. Open a **second** PowerShell window and log in again with the
same `ssh -i ...` command. Only close the first window once the second one works.
Check: `sudo fail2ban-client status sshd` shows the jail. `ssh ubuntu@<IP>` without `-i` is refused
(`Permission denied (publickey)`).

## 4. `docker`: Docker Engine + compose plugin
```bash
sudo bash ~/bootstrap.sh docker
exit                               # log out ...
ssh -i $env:USERPROFILE\.ssh\oracle-vm.key ubuntu@<IP>    # ... and in again (from PowerShell)
docker run --rm hello-world        # now works without sudo
```
| What | Why |
|---|---|
| Docker's GPG key in `/etc/apt/keyrings/docker.asc` + `/etc/apt/sources.list.d/docker.list` | Packages come from Docker's official repository and are checked against Docker's signing key (Ubuntu's own `docker.io` package lags behind and has no compose plugin) |
| `docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin` | The engine, the CLI, the container runtime, the image builder, and `docker compose` |
| `/etc/docker/daemon.json` with `max-size 10m, max-file 3` | By default container logs grow forever and can fill the disk. Now: at most 30 MB per container |
| `usermod -aG docker ubuntu` | Run `docker` without sudo. The docker group is effectively root, so only your own user is in it |

It only takes effect after logging in again (group membership is read at login).
Check: `docker compose version` prints a version, `docker info | grep -i architecture` says `aarch64`.

## 5. `firewall`: open 80/443 inside the VM
```bash
sudo bash ~/bootstrap.sh firewall
```
Oracle's Ubuntu images have their own iptables rules, and the INPUT chain ends with **`REJECT all`**. A port opened
only in the console's security list is still blocked by the VM itself. This is the most common "why can't I
reach my VM" trap on Oracle Cloud.

| What | Why |
|---|---|
| `iptables -C INPUT ... --dport 80 -j ACCEPT` | Is the rule already there? (`-C` = check) Then nothing changes |
| find the line number of the `REJECT` rule, `iptables -I INPUT <n> -p tcp -m state --state NEW --dport 80 -j ACCEPT` | Insert the allow rule **before** the REJECT (rules are read top-down, the first match wins). The same for 443 |
| `iptables-persistent` + `netfilter-persistent save` | Writes the rules to `/etc/iptables/rules.v4`, so they're back after a reboot |

Don't use `ufw` on these images (it fights with Oracle's rules).
**Docker note:** ports *published* by Docker (`ports:` in compose) skip the INPUT chain entirely. That's why our
compose files publish only on `127.0.0.1`, and only Nginx (80/443) faces the internet.
Check: the printed INPUT chain shows `ACCEPT tcp dpt:80` and `dpt:443` above the `REJECT` line.

## 6. `nginx <DOMAIN>`: web server with a placeholder page
```bash
sudo bash ~/bootstrap.sh nginx <DOMAIN>
```
| What | Why |
|---|---|
| `apt-get install nginx` | The public entry point: HTTPS ends here, and it forwards `/api/` to the gateway (`proxy` part, section 11) |
| `/var/www/flashsale/index.html` | A placeholder, so you can see that ports, DNS and later HTTPS work |
| `/etc/nginx/sites-available/flashsale` with `server_name <DOMAIN>`, `server_tokens off`; link in `sites-enabled`; default site removed | One site for your domain. `server_tokens off` hides the Nginx version. certbot needs a `server_name` to attach the certificate to |
| `nginx -t` then `systemctl reload nginx` | Test first, then apply without dropping connections |

Running this part again after the `https` part won't overwrite the HTTPS settings certbot added.
Check: browse to `http://<DOMAIN>`: you see "Flash-sale platform". If not, see Troubleshooting.

## 7. `https <DOMAIN> [email]`: Let's Encrypt certificate
```bash
sudo bash ~/bootstrap.sh https <DOMAIN>                     # recommended: no email
sudo bash ~/bootstrap.sh https <DOMAIN> you@example.com     # optional: with an account email
```
| What | Why |
|---|---|
| DNS check (`getent ahostsv4 <DOMAIN>`) | Prints the IP the domain points to. It must be `<IP>`, or Let's Encrypt can't reach you |
| `apt-get install certbot python3-certbot-nginx` | The official Let's Encrypt client and its Nginx plugin |
| `certbot --nginx -d <DOMAIN> --non-interactive --agree-tos --redirect -m <email>` | Proves you control the domain (Let's Encrypt fetches a token over port 80), gets a free 90-day certificate, adds the HTTPS server to the Nginx site, and redirects HTTP → HTTPS. The email is optional: it's only the contact for your Let's Encrypt account (never in the certificate, not public). Let's Encrypt stopped sending expiry-warning emails in 2025, so renewal is what keeps you safe (next row). Without an email the script passes `--register-unsafely-without-email`, which only means "no recovery contact"; the certificate is the same |
| `certbot renew --dry-run` + the `certbot.timer` | Renewal runs twice a day and renews ~30 days before expiry. The dry run proves it will work |

Let's Encrypt limits repeated requests (5 certificates for the same name per week). If this part fails, fix the
cause first instead of re-running it in a loop.
Check: `https://<DOMAIN>` shows a padlock, and `http://<DOMAIN>` jumps to https.

## 8. `app`: application folder
```bash
sudo bash ~/bootstrap.sh app
```
| What | Why |
|---|---|
| `/opt/flashsale` owned by `ubuntu` | One place for everything the platform needs on this VM |
| `git clone https://github.com/anurag42work/flash-sale-platform.git /opt/flashsale/src` (or `git pull --ff-only` if already there) | The repo is public, so HTTPS needs no key. `--ff-only` never creates merge commits on the server |
| `/opt/flashsale/.env`, mode `600` | Secrets (DB passwords, JWT keys) are typed in here by hand on the VM, and only `ubuntu` can read the file. They're never in git. It stays empty until step 2.8 |

Layout:
```
/opt/flashsale/
├── .env      (600, filled in step 2.8)
└── src/      (git clone of the repo)
```

## 9. `check <DOMAIN>`: verify everything
```bash
sudo bash ~/bootstrap.sh check <DOMAIN>
```
Prints `OK` / `FAIL` per item: swap, timezone, automatic updates, SSH settings, fail2ban, Docker + compose +
hello-world, ports 80/443 + saved rules, Nginx, HTTPS + redirect + renewal timer, repo, `.env` permissions.
It ends with `All checks passed.` That's Day 0 done.

## Troubleshooting
| Symptom | Likely cause → fix |
|---|---|
| `ssh: connect ... timed out` | Wrong IP, instance stopped, or port 22 missing in the security list |
| `Permission denied (publickey)` after the `ssh` part | You didn't use `-i ...oracle-vm.key`. Use the still-open first window to check `/etc/ssh/sshd_config.d/00-flashsale.conf` |
| `UNPROTECTED PRIVATE KEY FILE` on Windows | Run the `icacls ... /inheritance:r /grant:r "$($env:USERNAME):R"` command from step 0.1 |
| `http://<DOMAIN>` doesn't load, `curl http://localhost` on the VM works | Port 80 is blocked: check the security list ingress rule **and** `sudo iptables -L INPUT -n --line-numbers` (ACCEPT 80 must be above REJECT) |
| certbot: `Timeout during connect (likely firewall problem)` | Same as above: Let's Encrypt couldn't reach port 80 |
| certbot: `DNS problem: NXDOMAIN` or the wrong IP | DuckDNS isn't pointing to `<IP>` yet (it can take a minute) |
| `docker: permission denied ... docker.sock` | You haven't logged out and in since the `docker` part |
| `apt` "Could not get lock" | Automatic updates are running right after boot: wait a few minutes and retry |

## 10. Deploy the whole platform (step 2.8)
Everything runs from `deploy/compose.yml`: Postgres, Redis, Kafka and the 5 services, each with a memory limit, on
one internal Docker network. **Only the gateway is published, on the VM's `127.0.0.1:8080`.** Nothing is reachable
from the internet except Nginx (80/443). Design and alternatives: `docs/decisions/009-vm-deployment.md`.

### Deploy (as ubuntu, no sudo)
```bash
bash /opt/flashsale/src/scripts/vm/manual-deploy.sh
```
| Step | What happens |
|---|---|
| `git pull --ff-only` | Fetches the latest `main` into `/opt/flashsale/src` (`--no-pull` skips this) |
| `.env` | First run: adds random passwords (`POSTGRES_PASSWORD`, `*_DB_PASSWORD`), `APP_UID`/`APP_GID`, `KEYS_DIR`. Later runs only add what's missing, never change a value (Postgres sets the role passwords once) |
| `keys/` | First run: creates the JWT RS256 key pair (`jwt-private.pem` 600, folder 700). Kept afterwards (a new key logs everyone out) |
| `docker compose config` | Stops early if a secret is missing or the compose file is broken |
| build ×5, one after another | `deploy/Dockerfile` with `SERVICE=<name>`: Maven inside Docker, then a small non-root JRE image. Prints the time per image. The first build downloads base images and all Maven dependencies; later builds reuse the cache |
| `docker compose up -d` | Starts or recreates what changed. Order: Postgres/Redis/Kafka healthy → services → gateway |
| wait for healthy (max 5 min) | Every container has a healthcheck (`/actuator/health/readiness` for the services) |
| `docker image prune -f` | Deletes old untagged images so the disk doesn't fill up |
| status | `docker compose ps` and `docker stats` (memory per container) |

**Please paste the build times and the `docker stats` table:** they go into `docs/progress.md` as the first
measured numbers on the VM.

### End-to-end check
```bash
bash /opt/flashsale/src/scripts/vm/e2e-flow.sh
```
It runs the whole flow through the gateway:
1. An admin is registered (once) and promoted to ADMIN with one `psql` `UPDATE` (public sign-up always creates
   USER). Its password is kept in `.env` as `E2E_ADMIN_PASSWORD`.
2. The admin creates a product with 10 in stock.
3. A new buyer registers, logs in, and orders 2.
4. The script polls the order until payment has decided.
5. It checks the stock: **CONFIRMED** → 8 left, **FAILED** (the mock provider declines 10 %) → back to 10 after
   the saga's release.

It ends with `PASSED: ...`. Run it at most a few times a minute: login is rate-limited to 5 per minute per IP.

### Use the API from your laptop: SSH tunnel
```powershell
ssh -i $env:USERPROFILE\.ssh\oracle-vm.key -L 8080:localhost:8080 ubuntu@<IP>
```
While that window stays open, `http://localhost:8080` **on your laptop** is the VM's gateway (`-L` forwards your
local port 8080 through SSH to `localhost:8080` on the VM). Nothing is opened to the internet. Example from a
second PowerShell window:
```powershell
curl.exe -s http://localhost:8080/api/products?size=3
```

### Check that nothing internal is exposed
```bash
sudo ss -tlnp | grep -E ':(8080|8081|8082|8083|8084|5432|6379|9092|9090|3000|9411)\b'
```
Expected: `127.0.0.1:8080` (gateway) and, from step 4.1, `127.0.0.1:9090` (Prometheus), `127.0.0.1:3000` (Grafana) and, from step 4.2, `127.0.0.1:9411` (Zipkin), all docker-proxy. Nothing on `0.0.0.0` or `*`.

### Everyday commands
```bash
cd /opt/flashsale/src
alias dc='docker compose -f deploy/compose.yml -f deploy/compose.obs.yml --env-file /opt/flashsale/.env'   # + observability (step 4.1)
dc ps                              # what runs, health
dc logs -f --tail=100 order-service # follow one service's logs
dc restart payment-service         # restart one service
dc stop                            # stop everything (data stays)
dc up -d                           # start again without rebuilding
COMPOSE_FILE=deploy/compose.yml ENV_FILE=/opt/flashsale/.env scripts/dlt.sh topics   # dead-letter topics
```
**Careful:** `dc down -v` deletes the Postgres and Kafka volumes, so **all data is gone**. Postgres then
initialises again with the passwords from `.env`, which still match.

### Troubleshooting the deploy
| Symptom | Likely cause → fix |
|---|---|
| `required variable ... is missing a value` | `.env` is incomplete: run `manual-deploy.sh` (it adds what's missing) |
| A build dies or the VM gets very slow | Memory while compiling: check `free -h` (swap should be 4 GB, bootstrap `system`). Builds run one at a time on purpose |
| `Failed to validate Maven distribution SHA-256` | The build stage is missing `unzip`; make sure the repo is up to date (`deploy/Dockerfile` installs it) |
| auth-service unhealthy, log says it can't read `/keys/...` | `APP_UID`/`APP_GID` in `.env` don't match the owner of `/opt/flashsale/keys` (`ls -ln /opt/flashsale/keys`) |
| A service unhealthy: `password authentication failed` | The password in `.env` was changed after Postgres was first initialised. Put the old value back, or reset the data (`dc down -v`, deletes everything) |
| `dc logs <service>` shows `OutOfMemoryError` and restarts | Its `mem_limit` is too small for the load: raise it in `deploy/compose.yml` and redeploy |
| A container stays `(health: starting)` and `dc ps` shows "Up 5 seconds" long after the deploy | It's in a **restart loop** (it crashes, Docker restarts it). `docker inspect <container> --format '{{.RestartCount}} {{.State.ExitCode}} {{.State.OOMKilled}}'`, then `dc logs --tail=80 <service>` for the first `Caused by`. `manual-deploy.sh` prints both when it times out |
| `No implementation of the random number generator algorithm ...` (or another class missing at startup only on the VM) | The runtime image is a JRE with fewer JDK modules than the JDK the tests use (here `jdk.random`). Use an API from `java.base`, or add the module to the runtime |

## 11. `proxy <DOMAIN>`: HTTPS to the gateway (step 3.1)
Needs the `https` part (certificate) and the repo clone (`app` part). Run it from the clone, so it uses the repo's
`deploy/nginx/flashsale.conf`:
```bash
cd /opt/flashsale/src && git pull --ff-only
sudo bash scripts/vm/bootstrap.sh proxy <DOMAIN>
```
| What | Why |
|---|---|
| Copies the certbot-managed site to `/etc/nginx/sites-available/flashsale.before-proxy` (once) | To undo: copy it back and `sudo systemctl reload nginx` |
| Writes the site from `deploy/nginx/flashsale.conf` with your domain | The config is in git (reviewed, versioned). It is no longer whatever certbot edited in place. It uses certbot's certificate files |
| `/api/` and `= /actuator/health` → `127.0.0.1:8080`; everything else → placeholder page | Only the API and the health check leave the VM. `/actuator/env` etc. get 404 from Nginx |
| `X-Forwarded-For $remote_addr` (overwrite), `Forwarded ""` (cleared) | The gateway rate-limits per client IP from this header (`forward-headers-strategy: native`). Overwriting it means a client can't pick its own IP (decision 011, section 7) |
| `client_max_body_size 1m`, `proxy_read_timeout 20s` | Big bodies stop at Nginx (413). The gateway's own 15 s timeout (504 ProblemDetail) fires first |
| `nginx -t` (the old site comes back if it fails), reload, `certbot renew --dry-run` | Never leaves a broken config live; proves renewals still work with the new site |

Check (with the stack running):
```bash
curl -s https://<DOMAIN>/actuator/health                     # {"status":"UP"}
curl -s "https://<DOMAIN>/api/products?size=2"               # JSON page of products
curl -s -o /dev/null -w "%{http_code}\n" https://<DOMAIN>/actuator/env   # 404
sudo bash scripts/vm/bootstrap.sh check <DOMAIN>             # now includes 2 proxy checks
```
The same works from your laptop's PowerShell with `curl.exe`. The SSH tunnel (section 10) is no longer needed
for the API.

| Symptom | Likely cause → fix |
|---|---|
| `502 Bad Gateway` | The gateway isn't running or not healthy yet: `dc ps`, `dc logs gateway-service` |
| `504 Gateway Time-out` (HTML, from Nginx) | Gateway took over 20 s; normally the gateway answers 504 itself at 15 s. Look at the slow downstream |
| Every user gets 429 on login at once | Nginx is appending instead of overwriting `X-Forwarded-For`, or the gateway lost `forward-headers-strategy: native`: all clients share one bucket |
| `no certificate for <DOMAIN>` | Run the `https` part first; the domain must be exactly the one certbot used |

## 12. CI/CD: GitHub Actions deploys every push to `main` (step 3.2)
Pipeline and alternatives: [decision 012](../decisions/012-ci-cd.md). In short:
- a PR runs `ci.yml`: `test` (mvn verify) and `stack` (all 8 containers + e2e on the runner)
- a push to `main` runs `deploy.yml`: CI → 5 images (amd64 + arm64) to `ghcr.io/<owner>/flashsale/<service>:<sha>` →
  SSH → `scripts/vm/deploy.sh <sha>` → smoke test over HTTPS

### One-time setup
**1. A key pair only for GitHub Actions** (laptop, PowerShell; no passphrase, because CI can't type one):
```powershell
ssh-keygen -t ed25519 -f $env:USERPROFILE\.ssh\flashsale-deploy -N '""' -C github-actions-deploy
Get-Content $env:USERPROFILE\.ssh\flashsale-deploy.pub
```
**2. Let that key run ONLY `deploy.sh`.** First copy the public key to the VM (laptop, PowerShell), then log in
with **your own** key:
```powershell
scp -i $env:USERPROFILE\.ssh\oracle-vm.key $env:USERPROFILE\.ssh\flashsale-deploy.pub ubuntu@<IP>:/tmp/flashsale-deploy.pub
ssh -i $env:USERPROFILE\.ssh\oracle-vm.key ubuntu@<IP>
```
Then **on the VM** (bash, prompt `ubuntu@...`). Not in PowerShell: there `>> ~/.ssh/authorized_keys` would write a
file on the laptop.
```bash
echo "restrict,command=\"bash /opt/flashsale/src/scripts/vm/deploy.sh\" $(tr -d '\r' < /tmp/flashsale-deploy.pub)" >> ~/.ssh/authorized_keys && rm /tmp/flashsale-deploy.pub
tail -n 1 ~/.ssh/authorized_keys   # ONE line: restrict,command="bash ..." ssh-ed25519 AAAA... github-actions-deploy
```
`tr -d '\r'` removes Windows line endings from the copied file.
| Part | Why |
|---|---|
| `restrict` | No shell, no port/agent/X11 forwarding, no TTY for this key |
| `command="bash .../deploy.sh"` | Whatever the client asks for, sshd runs `deploy.sh`. The requested text (the sha) arrives in `SSH_ORIGINAL_COMMAND`, and anything but a 40-hex sha is refused |

Your own key (`oracle-vm.key`) is a different line, so nothing changes for you.

Check (laptop, PowerShell, after `exit` from the VM; a failed try counts for fail2ban, 5 in 10 min = 1 h ban): `ssh -i $env:USERPROFILE\.ssh\flashsale-deploy ubuntu@<IP> hello`. The expected answer is
`ERROR: usage: deploy.sh <full 40-character git sha> (got: 'hello')`: the key works, and it can only deploy.

**3. The VM's host key, read on the VM itself** (VM, bash; not scanned over the network, which could be intercepted):
```bash
awk -v ip=<IP> '{ print ip, $1, $2 }' /etc/ssh/ssh_host_ed25519_key.pub
```
**4. Secrets and the variable** (laptop, PowerShell, in the repo folder; `gh` asks nothing and prints no values):
```powershell
gh secret set VM_HOST --body "<IP>"
gh secret set VM_USER --body "ubuntu"
gh secret set VM_SSH_KNOWN_HOSTS --body "<the line from step 3>"
Get-Content -Raw $env:USERPROFILE\.ssh\flashsale-deploy | gh secret set VM_SSH_KEY
gh variable set DOMAIN --body "<DOMAIN>"
gh secret list
```
Or in the browser: repo → Settings → Secrets and variables → Actions (Secrets tab, Variables tab).

| Name | Kind | What |
|---|---|---|
| `VM_HOST` | secret | The VM's public IP (the host key in `VM_SSH_KNOWN_HOSTS` is stored for this exact string) |
| `VM_USER` | secret | `ubuntu` |
| `VM_SSH_KEY` | secret | The PRIVATE key from step 1 (whole file, BEGIN/END lines included) |
| `VM_SSH_KNOWN_HOSTS` | secret | `<IP> ssh-ed25519 AAAA...` from step 3 |
| `DOMAIN` | variable | Not secret: it's in the certificate and DNS. Used for the smoke test and the deployment URL |
| `GITHUB_TOKEN` | automatic | Created by GitHub per run; the publish job uses it to push to GHCR. Nothing to create |

**5. Right after the first merge (before its `deploy` job starts, ~8 min): one manual pull on the VM.**
The VM clone doesn't contain `deploy.sh` yet. The CI key can only run `deploy.sh` from the clone, so it can't
update the clone itself. Once, on the VM:
`git -C /opt/flashsale/src pull --ff-only`. From then on, `deploy.sh` checks out every new commit itself. If you're
too late, the job fails with `bash: .../deploy.sh: No such file or directory`: pull, then open the failed run in
Actions → **Re-run failed jobs**.

Package visibility needs nothing. Packages pushed by Actions with `GITHUB_TOKEN` and linked to the repo (the
`org.opencontainers.image.source` label) inherit the repo's visibility: public here, so the VM pulls without a login.
This was confirmed on the first deploy (2026-11-29). Check: github.com/anurag42work?tab=packages shows the 5
`flashsale/<service>` packages as Public.

**6. Protect `main`** (after the checks have run once on a PR, so GitHub knows their names): repo → Settings →
Rules → Rulesets → New branch ruleset:
- target: the default branch
- turn on "Require a pull request before merging" and "Block force pushes"
- under "Require status checks to pass", add `test (mvn verify)` and `stack (8 containers + e2e)`

### Everyday use
| What | How |
|---|---|
| Deploy | Merge a PR into `main`. Actions → Deploy shows ci → publish (×5) → deploy, and the deployment appears under the repo's "Environments: production" |
| Redeploy the current `main` | Actions → Deploy → Run workflow |
| Which commit runs | On the VM: `grep IMAGE_TAG /opt/flashsale/.env`, or `git -C /opt/flashsale/src log -1 --oneline` |
| Roll back to the deploy before | `bash /opt/flashsale/src/scripts/vm/rollback.sh` (images still on the VM: no pull needed) |
| Roll back to a given commit | `bash /opt/flashsale/src/scripts/vm/rollback.sh <sha>` (a short sha is fine) |
| Deploy without GitHub (Actions or GHCR down) | `bash /opt/flashsale/src/scripts/vm/manual-deploy.sh` (builds on the VM, as in step 2.8) |

After a rollback, `main` still holds the bad commit, and the next push deploys again. Fix forward with a PR
(`git revert` of the bad commit is the quickest).

Rollback and DB changes: Flyway migrations only go forward. Old code must work with the new schema, so add
columns and tables, and don't rename or drop them in the same release as the code that stops using them.

### Troubleshooting CI/CD
| Symptom | Likely cause → fix |
|---|---|
| deploy: `Host key verification failed` | `VM_SSH_KNOWN_HOSTS` doesn't match: redo step 3 (and step 4). The VM's host key changes only if the VM is rebuilt |
| deploy: `Permission denied (publickey)` | The `.pub` line isn't in `~/.ssh/authorized_keys`, or `VM_SSH_KEY` isn't the matching private key |
| deploy: `Load key ... invalid format` | `VM_SSH_KEY` is incomplete (copy the whole file including the BEGIN/END lines) |
| deploy: `connect ... timed out` | VM stopped, wrong `VM_HOST`, or port 22 closed in the security list |
| deploy: `unauthorized` / `denied` at pull | A package isn't public, or isn't linked to the repo. Package page → Package settings → Change visibility → Public |
| deploy: `not healthy after 600 s` (300 s before step 4.1) | The new version doesn't start: the job log shows the diagnostics. Roll back, then fix forward |
| smoke test fails, deploy step was green | The stack is healthy but not reachable from outside: Nginx (`systemctl status nginx`), certificate, DNS |
| `stack` job fails, `test` is green | A runtime-only problem: the job log has `docker compose logs` of every container |
| You can log in with the CI key and get a shell | The `restrict,command=...` prefix is missing in `authorized_keys`: fix it at once |

## 13. Observability: Prometheus + Grafana (step 4.1)
Design and alternatives: [decision 014](../decisions/014-metrics.md). `deploy.sh` starts `deploy/compose.obs.yml`
together with `deploy/compose.yml` (one project): Prometheus (127.0.0.1:9090) and Grafana (127.0.0.1:3000,
`/grafana/` through Nginx).

### One-time setup (in this order)
**1. BEFORE merging the step 4.1 PR:** give Grafana its admin password on the VM, or that deploy stops at
`compose config` ("required variable GRAFANA_ADMIN_PASSWORD is missing"; nothing is restarted):
```bash
grep -q '^GRAFANA_ADMIN_PASSWORD=' /opt/flashsale/.env || echo "GRAFANA_ADMIN_PASSWORD=$(openssl rand -hex 24)" >> /opt/flashsale/.env
grep -q '^DOMAIN=' /opt/flashsale/.env || echo "DOMAIN=<DOMAIN>" >> /opt/flashsale/.env     # optional: Grafana's absolute links
ls -l /opt/flashsale/.env                                                                    # still -rw------- (600)
```
**2. Merge** → the deploy starts 10 containers. Grafana's first start runs its database migrations (about 1-5 min,
measured on the laptop); `deploy.sh` waits up to 600 s.

**2b. Only 8 containers after that deploy?** (Happened on 2026-11-30.) `deploy.sh` reads itself into memory before it
checks out the new commit, so this one deploy still ran the old `deploy.sh`, which doesn't know `compose.obs.yml`.
Run the deploy once by hand (as ubuntu, same sha, the 8 app containers keep running):
```bash
bash /opt/flashsale/src/scripts/vm/deploy.sh $(git -C /opt/flashsale/src rev-parse HEAD)
```
The same applies whenever `deploy.sh` or `lib.sh` change: the change takes effect from the next deploy.

**3. AFTER the deploy** (the clone now has the new `bootstrap.sh` and Nginx site):
```bash
sudo bash /opt/flashsale/src/scripts/vm/bootstrap.sh grafana            # prints user + password ONCE: save them
sudo bash /opt/flashsale/src/scripts/vm/bootstrap.sh proxy <DOMAIN>     # installs the site with /grafana/
sudo bash /opt/flashsale/src/scripts/vm/bootstrap.sh check <DOMAIN>     # + 2 grafana checks
```
| What | Why |
|---|---|
| `grafana` part: random password → SHA-512 crypt hash in `/etc/nginx/flashsale-grafana.htpasswd` (root:www-data 640) | Lock 1 in front of Grafana. Re-running it sets a new password |
| `proxy` refuses to run without that file | The site references it; without it `/grafana/` would answer 500 |
| `proxy` keeps the live site as `flashsale.previous` and puts it back if `nginx -t` fails | Re-running after a config change can't leave a broken site live |

**4. Measure the memory** and write it into decision 011 section 6:
```bash
docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}\t{{.CPUPerc}}'
free -h
```

### Everyday use
| What | How |
|---|---|
| Dashboards | `https://<DOMAIN>/grafana/` → basic-auth user from step 3 → Grafana `admin` / `grep GRAFANA_ADMIN_PASSWORD /opt/flashsale/.env` → folder "Flash sale" |
| Prometheus UI (queries, targets, alerts) | Laptop: `ssh -L 9090:127.0.0.1:9090 ubuntu@<VM_IP>`, then http://localhost:9090 (Status → Targets, Alerts) |
| Is everything scraped? | Prometheus → Status → Targets: 5 services + prometheus, all UP. Or the "Services up" panel on dashboard 1 |
| Firing alerts | Dashboard 1 "Firing alerts", or Prometheus → Alerts. Nothing is sent anywhere (no Alertmanager) |
| Change a dashboard | Edit in Grafana → Export → Save to file → replace `deploy/grafana/dashboards/<n>.json` → PR. Grafana can't save over provisioned dashboards |
| Change an alert rule | Edit `deploy/prometheus/rules/alerts.yml` + its test in `tests/alerts-test.yml` → PR (CI runs `promtool test rules`) |

### Troubleshooting
| Symptom | Likely cause → fix |
|---|---|
| deploy: `required variable GRAFANA_ADMIN_PASSWORD is missing` | Step 1 was skipped: add the line, then Actions → Deploy → Run workflow |
| deploy: `not healthy after 600 s: grafana(...)` | First start still migrating, or OOM: the diagnostics show `OOM-killed=`; `dc logs grafana` |
| `/grafana/` → 500 | The basic-auth file is missing: run the `grafana` part |
| `/grafana/` → 502 | Grafana isn't running/healthy yet: `dc ps grafana`, `dc logs grafana` |
| `/grafana/` → 404 (placeholder page) | The new Nginx site isn't installed yet: run the `proxy` part |
| Target DOWN in Prometheus | That service is down or slow (> 5 s scrape timeout); alert ServiceDown fires after 1 min |
| Only 8 containers, no `prometheus`/`grafana` in `dc ps` | The deploy ran the previous `deploy.sh` (step 2b): run `deploy.sh <sha>` once by hand |
| A panel says "No data" | Nothing happened yet (e.g. no failed orders; Kafka producer metrics appear only after the first order since a restart), or the metric name changed: the CI `obs-check` lists panels without data |

(`dc` = `docker compose -f /opt/flashsale/src/deploy/compose.yml -f /opt/flashsale/src/deploy/compose.obs.yml --env-file /opt/flashsale/.env`)

## 14. Tracing (Zipkin) and JSON logs (step 4.2)
Design and alternatives: [decision 015](../decisions/015-tracing-logs.md). Nothing to set up by hand: the deploy starts
Zipkin (`compose.obs.yml`, 127.0.0.1:9411) and the services send their spans to it. The service logs are JSON lines.

**Once after the step 4.2 deploy (and after any change in `deploy/grafana/provisioning/datasources/`):** restart
Grafana. The deploy doesn't recreate it (its compose definition didn't change, only a file in a mounted folder), and
Grafana reads datasource files only at startup. Dashboards are re-read while it runs.
```bash
dc restart grafana     # ~1 min; then Explore lists Zipkin
```

| What | How |
|---|---|
| Look at a trace | Grafana → Explore → datasource **Zipkin** → query type *TraceID* → paste the trace id. Or *Search*: service, min duration |
| Zipkin's own UI | Laptop: `ssh -N -L 9411:127.0.0.1:9411 flashsale`, then http://localhost:9411/zipkin/ |
| Less tracing under load | `TRACING_SAMPLING_PROBABILITY=0.1` in `/opt/flashsale/.env`, then `bash /opt/flashsale/src/scripts/vm/deploy.sh $(git -C /opt/flashsale/src rev-parse HEAD)` (recreates the services with the new env). Remove the line for 1.0 again |
| Memory of Zipkin | `docker stats --no-stream flashsale-zipkin-1` (limit 448 MiB, keeps the newest 50 000 spans) |

### Find one slow order, starting from a log line
Every order step writes one INFO line; the payment line has the provider time. All lines carry `traceId`,
`correlationId` and `userId`.
```bash
dc logs --no-log-prefix payment-service | grep '"Payment for order' | grep -E ' in [0-9]{4,} ms' | tail -5   # >= 1 s
dc logs --no-log-prefix payment-service | grep '"Payment for order <ORDER_ID>' | grep -o '"traceId":"[0-9a-f]*"'
dc logs --no-log-prefix | grep '<TRACE_ID>'          # every log line of this order, in all services
```
Then open the trace id in Grafana (Explore → Zipkin → TraceID). The waterfall shows where the time went:

| Span (as in the trace, 2026-11-30) | Service | Long means |
|---|---|---|
| `http post` → `security filterchain before` / `secured request` | gateway | the whole request seen from outside; JWT check is in `security filterchain before` |
| `http post` (child of `secured request`) | gateway → order | the routed call to order-service |
| `http post /api/orders` | order | the request in order-service (catalog reserve, DB transaction) |
| `http post` → `http post /internal/inventory/{productid}/reserve` | order → catalog | stock reservation (client span in order, server span in catalog) |
| gap between the end of the request and `outbox publish` | order | the event waited in the outbox (relay polls every 500 ms; Kafka slow or down) |
| `outbox publish` → `order.created send` | order | relay publishing to Kafka (waits for the ack) |
| `order.created receive` | payment | Kafka consumer, contains the charge |
| `payment.provider.charge` | payment | the (mock) provider: latency, retries, timeouts (incident 005) |
| `outbox publish` → `payment.completed send` | payment | payment's relay |
| `payment.completed receive` | order | the saga step (order CONFIRMED / FAILED) |

The first order after the deploy (cold JVMs, one request) looked like this: 16 spans, request 650 ms (catalog reserve
242 ms of it), `outbox publish` ~0.35 s after the request ended, order CONFIRMED at 1.84 s
([screenshot](../img/trace-waterfall.png)). One request, not a benchmark: numbers under load come from step 4.3.

Starting from Zipkin instead: Search → service `payment-service`, min duration `1s` → open a trace → its trace id →
`dc logs --no-log-prefix | grep <TRACE_ID>`.

### Troubleshooting
| Symptom | Likely cause → fix |
|---|---|
| Zipkin missing from the datasource list in Explore | Grafana not restarted since the datasource file came: `dc restart grafana` (seen 2026-11-30) |
| Grafana Explore: "Zipkin: connection refused" | Zipkin not running: `dc ps zipkin`, `dc logs zipkin` (OOM → `Terminating due to java.lang.OutOfMemoryError`, Docker restarts it) |
| A trace is missing | Sampled out (`TRACING_SAMPLING_PROBABILITY` < 1), older than the newest 50 000 spans, or Zipkin restarted (in-memory) |
| An order is split into 2 traces | The trace was lost at a thread hop or the outbox: CI `obs-check` catches this; look at `outbox.trace_headers` of the row |
| Logs are plain text, not JSON | The container runs a pre-4.2 image or compose file (rollback): `dc config \| grep LOGGING_STRUCTURED` |

## 15. Load tests (step 4.3)
Design: [decision 016](../decisions/016-load-tests.md). Results go into [docs/performance.md](../performance.md).
k6 runs on the **laptop**, never on the VM.

### Before (VM, as ubuntu)
```bash
# 1. Raise only login/register (all k6 traffic is one IP) and trace 10 % of requests. Between the markers, so step 4
#    removes exactly these lines.
cat >> /opt/flashsale/.env <<'EOF'
# LOADTEST-BEGIN (remove after the test: runbook 15)
RATE_LIMIT_LOGIN_REPLENISH=50
RATE_LIMIT_LOGIN_BURST=200
RATE_LIMIT_LOGIN_TOKENS=1
RATE_LIMIT_AUTH_REPLENISH=50
RATE_LIMIT_AUTH_BURST=200
TRACING_SAMPLING_PROBABILITY=0.1
# LOADTEST-END
EOF
ls -l /opt/flashsale/.env                                                   # still -rw------- (600)
# 2. Recreate the services with the new env (same commit; compose only recreates what changed).
bash /opt/flashsale/src/scripts/vm/deploy.sh "$(git -C /opt/flashsale/src rev-parse HEAD)"
dc exec -T gateway-service env | grep RATE_LIMIT_LOGIN                      # 50 / 200 / 1
# 3. Products with stock (also sets the stock back to 1 000 000 before every run).
bash /opt/flashsale/src/scripts/vm/loadtest-seed.sh
```

### Run (laptop, PowerShell, repo root)
Close IntelliJ and other heavy apps, then `wsl --shutdown` (stops Docker): k6 gets the laptop's CPU and RAM.
```powershell
1..5 | ForEach-Object { curl.exe -o NUL -s -w "TCP connect %{time_connect} s`n" https://<DOMAIN>/actuator/health }   # ~ round-trip time (Oracle drops ping)
k6 run -e BASE_URL=https://<DOMAIN> -e RPS=50 loadtest/baseline.js
```
During the 5-minute hold, on the VM (second SSH window), the average busy CPU (100 % = both cores):
```bash
sleep 60; vmstat 5 61 | awk 'NR > 3 { busy += 100 - $15; n++ } END { printf "VM CPU busy: %.0f %% (avg of %d samples)\n", busy / n, n }'
```
(start it together with k6: it waits out the 1-minute ramp, then samples the 5-minute hold every 5 s; vmstat's first
line is the average since boot, so it is skipped).
Watch Grafana meanwhile: dashboard 1 (rate, errors, p95 per endpoint), 2 (CPU, GC, Hikari pending), 3 (consumer lag,
outbox_pending). Note what moves.

Then the next step: run `loadtest-seed.sh` again (stock reset), wait ~2 minutes (queues drain), next `RPS`
(50 → 100 → 200 → 400 ...) until a threshold fails or p95 jumps. How to read it: [performance.md](../performance.md)
"Breaking point". Each run writes `loadtest/results/<UTC time>-baseline-<rps>rps.json`; keep the real runs.

### After (VM): back to production limits
```bash
sed -i '/^# LOADTEST-BEGIN/,/^# LOADTEST-END/d' /opt/flashsale/.env
grep -c 'RATE_LIMIT\|TRACING_SAMPLING' /opt/flashsale/.env                  # 0
bash /opt/flashsale/src/scripts/vm/deploy.sh "$(git -C /opt/flashsale/src rev-parse HEAD)"
dc exec -T gateway-service env | grep RATE_LIMIT_LOGIN                      # 1 / 60 / 12 again
```
Don't leave the raised values in: while they are set, login allows 50 attempts per second per IP for everybody.

| Symptom | Cause → fix |
|---|---|
| k6 setup: `register: HTTP 429` or `login: HTTP 429` | Limits not raised: step 1 + 2 of "Before", check with `dc exec -T gateway-service env` |
| k6 setup: `only N LOAD- products found` | Seed not run: `loadtest-seed.sh` |
| Orders fail with 409 | Stock used up: `loadtest-seed.sh` resets it |
| `dropped iterations` > 0 with the VM idle | The laptop can't keep up: close apps, lower `RPS`, check Task Manager |

## What comes next
- **Day 3 (3.3):** a k6 smoke test (`loadtest/smoke.js`) against the live URL.
