# Decision 012: CI/CD with GitHub Actions (test → publish → deploy → smoke test)

**Status:** accepted (step 3.2, 2026-11-29) · **Scope:** `.github/workflows/`, `scripts/vm/deploy.sh`,
`scripts/vm/rollback.sh`, `scripts/vm/lib.sh`, `scripts/ci/`, `deploy/compose.yml` (`image:`)

Builds on [decision 009](009-vm-deployment.md) (VM layout, secrets on the VM) and
[decision 011](011-docker-images.md) (multi-arch images without QEMU, image HEALTHCHECK).

## The pipeline in one picture
```
pull request ──> ci.yml: test (mvn verify) ─┐
                         stack (8 containers + e2e) ─┘──> green check on the PR (required by branch protection)

push to main ──> deploy.yml: ci (calls ci.yml) ──> publish (5 images, amd64+arm64, GHCR)
                                              ──> deploy (SSH -> deploy.sh <sha> on the VM) ──> smoke test over HTTPS
```

## 1. One pipeline per push: `deploy.yml` calls `ci.yml` (chosen) vs `workflow_run`
- `ci.yml` runs on `pull_request` and as a reusable workflow (`workflow_call`). `deploy.yml` runs on `push` to
  `main` and starts with `uses: ./.github/workflows/ci.yml`. `publish` and `deploy` then `needs:` it, so nothing is
  published or deployed unless the same commit's tests passed, and the whole chain is one run in the Actions tab.
- CI runs on pull requests and on `main`, not on every push to a feature branch: work reaches `main` only through a
  PR (CLAUDE.md), and the PR run is the check that branch protection requires.
- **Alternative:** `deploy.yml` with `on: workflow_run` (what the five-day plan says). It runs the workflow
  file from the default branch, not the commit being deployed. It appears as a separate run, and you have to pass
  `head_sha` along yourself and check `conclusion == success` by hand. That's more moving parts for the same
  result.

## 2. What CI tests
| Job | What | Why |
|---|---|---|
| `test` | `./mvnw -B verify`: all modules, unit tests + Testcontainers ITs (Docker is on `ubuntu-24.04` runners) | The full suite, which the 8 GB laptop never runs (CLAUDE.md) |
| `stack` | Build the 5 images, start the whole `deploy/compose.yml` with **fresh volumes**, wait for 8/8 healthy, run `e2e-flow.sh`, check that every Kafka consumer group has partitions | Starts every runtime image once: the `jdk.random` crash (step 2.8) would have failed here. It also tests the fresh Kafka volume with auto-create off (todo from 3.1) on every run |

- The runner has 16 GB, and the compose limits add up to ~5 GB.
- Builds run one after another, as on the VM: they share the Maven cache mount, and parallel writes to one
  `~/.m2` aren't safe.
- **Trade-off:** `stack` builds its own amd64 images from the same commit. It does not test the exact bytes that
  `publish` pushes. "Build once, test the artifact, deploy it" would publish first and let `stack` pull, but PRs
  (forks especially) can't push to the registry, and it makes every main run slower. Same Dockerfile + same commit
  is close enough here. The VM's own health wait then checks the real arm64 images.

## 3. Registry: GHCR, public packages (chosen) vs private + a token on the VM
- Images: `ghcr.io/<owner>/flashsale/<service>:<git-sha>` and `:latest`. They are nested under `flashsale/` so they
  don't clash with other projects of the same owner (the plan's shorter `ghcr.io/<owner>/<service>` would).
- `publish` logs in with the built-in `GITHUB_TOKEN` (`packages: write`, only in that job). There is no personal
  token in CI.
- The label `org.opencontainers.image.source` links each package to the repo.
- **Packages are public.** The repo is public, and the images contain no secrets (`.dockerignore` keeps `.env`,
  `keys/` and `*.pem` out; passwords and JWT keys only exist on the VM). The VM pulls without logging in.
- **Alternative:** private packages + a `read:packages` personal access token stored on the VM. Nobody else can
  pull, but it's one more long-lived secret to keep and rotate, and it is pointless while the source is public.
- Measured on the first deploy (2026-11-29): the packages were public from the start. Packages that Actions pushes with
  `GITHUB_TOKEN` and links to the repo (the label above) inherit the repo's visibility, so there was no manual step.
  (The plan expected private packages and a failed first deploy; that was wrong.)

## 4. The tag is the git sha (chosen) vs only `latest` or version numbers
- `IMAGE_TAG=<40-char sha>` in `/opt/flashsale/.env` says exactly which commit runs. Rollback = deploy an older
  sha. `latest` is pushed for convenience only; the VM never deploys `latest`, because "latest" changes under you.
- **Alternative:** semantic versions (`v1.4.2`). Readable, but they need a release step. Overkill for
  trunk-based continuous deploy.

## 5. Deploying: SSH + one script on the VM (chosen) vs a pull agent or a third-party action
- The job runs `ssh deploy-key@VM <sha>`. On the VM, `scripts/vm/deploy.sh <sha>`:
  1. checks the sha (40 hex characters)
  2. checks out that commit, so the compose file and Nginx config match the images
  3. sets `IMAGE_TAG` and keeps the old value as `PREVIOUS_IMAGE_TAG`
  4. `compose pull`, then `up -d --no-build`
  5. waits for healthy, printing the same diagnostics as `manual-deploy.sh` (shared in `scripts/vm/lib.sh`)
  6. removes older image tags, keeping the current and previous ones
- The job then smoke-tests `https://<domain>/actuator/health` (and one `/api/products` call) through Nginx, from
  outside, and fails if it isn't UP within ~2 minutes.
  The smoke test doesn't check *which* version answers. `deploy.sh` has already waited for the new containers to be
  healthy, and the ssh step fails otherwise. The smoke test adds the outside path: DNS, TLS, Nginx.
- Plain `ssh`, not `appleboy/ssh-action`: one less third-party action that gets the private key. All
  third-party actions are pinned by commit sha, so a moved tag can't change the code that runs.
- **Alternative:** a pull-based agent on the VM (Watchtower, or a cron job that checks the registry). No inbound
  SSH from CI, but deploys are no longer tied to a pipeline run. You couldn't tell from GitHub whether a deploy
  worked, and there's one more service. Not asked for (CLAUDE.md: no new services).

## 6. The CI SSH key can only deploy (chosen) vs a normal key for `ubuntu`
- A **separate ed25519 key pair just for GitHub Actions**. It's never your personal key, so you can revoke it
  alone. In `~/.ssh/authorized_keys` it has `restrict,command="bash /opt/flashsale/src/scripts/vm/deploy.sh"`:
  - `restrict`: no shell, no port forwarding, no agent forwarding, no TTY
  - `command=`: whatever the client asks to run, sshd runs `deploy.sh`, and the requested text (the sha) arrives
    in `SSH_ORIGINAL_COMMAND`. `deploy.sh` accepts only a 40-hex sha.
  - A stolen CI key can only redeploy a commit that is already on GitHub. Anyone who can merge to `main` already
    controls what runs on the VM, so nothing extra is exposed.
- The host key is pinned: `VM_SSH_KNOWN_HOSTS` is copied from the VM's own `/etc/ssh/ssh_host_ed25519_key.pub`,
  not scanned over the network, and the job uses `StrictHostKeyChecking=yes`. Without that, someone between
  GitHub and the VM could pose as the VM. (`StrictHostKeyChecking=no` is the common shortcut that throws that
  protection away.)
- `deploy.sh` wraps everything in a `main` function called on the last line. Bash then has read the whole script
  before `git checkout` replaces the file it is running from.
- **Alternative:** a plain key for `ubuntu`. It's simpler, but a leaked key is a full shell with Docker access,
  which on this VM is root in all but name.

## 7. Rollback by hand (chosen) vs automatic rollback
- `scripts/vm/rollback.sh [sha]` = `deploy.sh` with the given sha, or with `PREVIOUS_IMAGE_TAG`. The previous
  images are still on the VM, so it's fast and works even if GHCR is down.
- A failed deploy fails the job (red in Actions) and prints the rollback command. The stack is left as it is for
  you to look at.
- **Alternative:** `deploy.sh` rolls back by itself when the new version is unhealthy. Less downtime, but
  failures get hidden ("green" after a silent rollback), and it's easy to get wrong for DB migrations: Flyway
  migrations only go forward. Possible later, once there's alerting (Day 4).

## 7b. Warm up after the deploy with a script (chosen, C2b) vs inside each service
- A 200-user flash sale on freshly started services had 132 unexpected answers, on warm ones 0
  ([performance.md](../performance.md)). `deploy.sh` now ends with `scripts/vm/warm-up.sh`: 40 rounds of real requests.
  If the last round still has unexpected answers the job is red, but the new version keeps running.
- Cost: every deploy takes about 4 minutes longer and leaves 20 users and 1600 orders for the product `WARMUP-STOCK`.
  Users can already reach the new version while it warms up.
- **A change to `deploy.sh` itself works one deploy later:** the VM starts the `deploy.sh` of the version that is running,
  and bash has read all of it before it checks out the new commit. So the deploy that added the warm-up (`e521ec3`)
  didn't warm up. Starting the new script after the checkout would fix that, but a broken `deploy.sh` would then
  take effect at once; kept as it is.
- **Alternative:** each service warms itself up before it reports "ready". No user reaches a cold service, but it
  needs code in five services, and an order can only be warmed up when the other services are running too.
- **Alternative:** two sets of containers, switch Nginx when the new one is warm (blue/green). No user notices the
  deploy, but it needs about twice the memory for the services.

## 8. Guard rails
- `concurrency: production` (no cancel): two pushes never deploy at the same time; the second waits.
- `environment: production` in the deploy job: GitHub shows a deployment history with the URL, and you can add
  required reviewers later without changing the workflow.
- Minimal `permissions:` per workflow and job (`contents: read`; `packages: write` only for `publish`).
- Secrets are only passed via `env:` and never echoed. The SSH key is written to a `600` file and deleted at the end
  (the runner is thrown away anyway).
- Branch protection on `main`: PR required + the `CI` checks must pass (from Day 3, five-day plan).

## 9. What stays manual
- `manual-deploy.sh` (build on the VM) stays as the fallback if GitHub Actions or GHCR is down. It now forces
  `IMAGE_PREFIX=flashsale IMAGE_TAG=local`, so it never mixes local builds with registry tags.
- First-time secrets (`.env` passwords, JWT keys) are still created by `manual-deploy.sh`; `deploy.sh` refuses to
  run when `.env` is incomplete. Rotating them is still an open topic (decision 009).

## 10. Measured (2026-11-29, GitHub-hosted `ubuntu-24.04` runners, Oracle A1 VM 2 OCPU / 12 GB)
First PR runs (PR #21):
- run 1: `test` failed after 1 m 2 s. `GatewayRateLimitIT` assumed 6 requests within 0.5 s; the runner needs ~50–80 ms per
  request (laptop ~15 ms), so a token refilled. Fixed by asserting invariants (requests until the first 429), and CI now
  uses `-fae`.
- run 2: `test` 5 m 13 s (all 6 modules), `stack` 2 m 6 s:
  - builds: auth 28 s (Maven deps), the others 6–7 s
  - 8/8 healthy 39 s after `up`, ~1.7 GiB in total
  - e2e: CONFIRMED in ~1 s, and every Kafka consumer group was assigned on a fresh volume

First deploy (merge commit `3dea78d`, run Deploy #1):
| Stage | Duration |
|---|---|
| ci / test | 6 m 0 s |
| ci / stack (parallel) | 2 m 10 s |
| publish ×5 (parallel, amd64 + arm64 each) | 1 m 24 s – 1 m 49 s |
| deploy (ssh + `deploy.sh` + smoke test) | 1 m 46 s |
| **merge → live** | **~10 m 45 s** |

- `deploy.sh` recreated only the 5 services; Postgres, Redis and Kafka kept running.
- The smoke test got health UP on the first attempt. `GET /api/products` was 200 in 1.6 s, but that was the first
  request after a restart (cold JVMs), so it is not a latency figure.
- The VM's `.env` after the deploy: `IMAGE_PREFIX=ghcr.io/anurag42work/flashsale`, `IMAGE_TAG=3dea78d…`.
- The biggest share of the time is `ci / test`, i.e. the order and payment ITs (~1.5 min each). They're the first
  place to look if the pipeline needs to get faster.

First rollback (2026-11-29, by hand on the VM, after Deploy #2 of `0abc11b`):
- `rollback.sh` without an argument read `PREVIOUS_IMAGE_TAG=3dea78d` and redeployed it. The tags swapped
  (`IMAGE_TAG=3dea78d`, `PREVIOUS_IMAGE_TAG=0abc11b`).
- The images were still on the VM: `compose pull` only checked the registry, ~2 s per image.
- Only the 5 services were recreated; infra kept running. 8/8 healthy, the gateway last (~59 s, it waits for auth).
  The total time was not measured exactly (about 1–2 minutes from the log).
- Actions → Deploy → Run workflow then brought the VM back to `0abc11b` (`IMAGE_TAG=0abc11b`, `PREVIOUS_IMAGE_TAG=3dea78d`).
