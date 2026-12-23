# First manual deploy (pre-Azure, by hand)

Goal: prove the production path end to end on the VM, by hand, before automating it (T123 `deploy.sh`
will do exactly these steps). Scope: `web`, `api-gateway` and `caddy` only. `user-service` is left out
because there is no database yet (T115 deferred), so the Angular app loads and the gateway answers, but
sign-in does not work yet.

What this proves: images pull from GHCR, Caddy gets a certificate, HTTPS routes `/` to `web` and `/api/*`
to the gateway, and the gateway's real-client-IP trust (T126) works behind Caddy.

Values used below: VM `129.225.94.34`, login user `deploy`, key `~/.ssh/karwan_oci`, domain
`kaarwan.duckdns.org`, GitHub owner `anmoljainworkmail-star`, compose project name `karwan`.

## Part A - before touching the VM (laptop and browser)

1. **Pick the image tag.** GitHub -> repo -> Packages (or Actions -> latest green run summary). Choose a
   `sha7` tag that exists for BOTH `karwan-web` and `karwan-api-gateway`. The newest run after T126 is
   `60927b4`; the very first run (`0d59e74`) built all ten images, so it is the fallback.
   Why: compose pulls by an immutable tag, never `latest`.
2. **Create a read-only GHCR token.** GitHub -> Settings -> Developer settings -> Personal access tokens
   -> Tokens (classic) -> Generate new -> scope `read:packages` only -> 7-day expiry. Copy it once.
   Why: the images are private by default; the VM needs a credential that can read them and nothing else.
   (Alternative: make each package public; not recommended.)
3. **Check you can reach the VM.** Port 22 allows only your IP (T112). If your IP changed, update the OCI
   security list first.
   `ssh -i ~/.ssh/karwan_oci deploy@129.225.94.34 'uname -m && free -h && docker --version'`
   Expect: `x86_64`, about 1 GB RAM plus 2 GB swap, a Docker version.
4. **Check the network doors are open** (done in T112/T113): OCI security list and host iptables allow
   TCP 80 and 443; `kaarwan.duckdns.org` resolves to `129.225.94.34`.
   `nslookup kaarwan.duckdns.org` should print `129.225.94.34`.

## Part B - put the files on the VM (laptop, Git Bash, repo root)

5. **Copy the deploy folder.**
   `scp -i ~/.ssh/karwan_oci -r src/infra/prod/. deploy@129.225.94.34:/opt/karwan/`
   Why: the compose file, Caddyfile, `redis.conf`, `kafka-init.sh` and `mongo-init/` are plain text, not
   baked into any image; the whole folder is the unit of deployment (T123 will copy it the same way).
   Expect: the file list scrolls by; no password prompt (key login).

## Part C - configure and start (on the VM)

6. **Log in and go to the folder.**
   `ssh -i ~/.ssh/karwan_oci deploy@129.225.94.34` then `cd /opt/karwan`
7. **Create `.env` from the example.**
   `cp .env.prod.example .env && chmod 600 .env`
   Why: `.env` holds secrets, so only the `deploy` user may read it. It is never committed.
8. **Edit the four values that matter now** (replace the e-mail with your own):
   ```
   sed -i 's/^GHCR_OWNER=.*/GHCR_OWNER=anmoljainworkmail-star/' .env
   sed -i 's/^IMAGE_TAG=.*/IMAGE_TAG=60927b4/' .env
   sed -i 's/^SITE_ADDRESS=.*/SITE_ADDRESS=kaarwan.duckdns.org/' .env
   sed -i 's/^ACME_EMAIL=.*/ACME_EMAIL=you@example.com/' .env
   grep -E '^(GHCR_OWNER|IMAGE_TAG|SITE_ADDRESS|ACME_EMAIL|ACME_CA)=' .env
   ```
   Leave `ACME_CA` on the staging URL for now (a practice certificate with no rate limit). Leave the other
   `CHANGE_ME` values: compose needs every required variable set to render the file, even for services we
   will not start, and `user-service` is not started.
9. **Make `docker compose` shorter** for this session: `export COMPOSE_FILE=docker-compose.prod.yml`
   Check the file renders: `docker compose config --quiet && echo CONFIG_OK`
10. **Log in to GHCR.**
    ```
    read -s -p "GHCR token: " T; echo
    echo "$T" | docker login ghcr.io -u anmoljainworkmail-star --password-stdin
    unset T
    ```
    Expect: `Login Succeeded`. (`read -s` keeps the token out of the screen and shell history; it is saved in
    `~/.docker/config.json` on the VM; run `docker logout ghcr.io` when finished and revoke the token later.)
11. **Pull the three images.**
    `docker compose pull web api-gateway caddy`
    Expect: three images pulled. `manifest unknown` means that tag does not exist for that image (pick a
    different `IMAGE_TAG`); `unauthorized` means the token or owner name is wrong.
12. **Start them.**
    `docker compose up -d web api-gateway caddy`
    Why explicit names: a plain `up -d` would also start `user-service`, which needs a real database.

## Part D - watch it work (on the VM)

13. **Containers healthy.** `docker compose ps` (repeat for up to a minute)
    Expect: `web`, `api-gateway`, `caddy` all `Up`, the first two `(healthy)`.
14. **Certificate obtained.** `docker compose logs caddy | grep -i -E "obtain|certificate|acme|error"`
    Expect: lines such as `certificate obtained successfully`. A challenge failure here usually means DNS
    does not point at the VM or port 80/443 is blocked (step 4).
15. **Memory.** `docker stats --no-stream` and `free -h`
    Expect: gateway well under 160 MB, caddy under 48 MB, swap barely used.

## Part E - test from the outside (laptop)

16. **HTTP redirects to HTTPS.** `curl -sI http://kaarwan.duckdns.org | head -3` -> `308` and a
    `location: https://...` header.
17. **Gateway through Caddy** (`-k` because the staging certificate is untrusted):
    `curl -sk https://kaarwan.duckdns.org/api/health -w "\n%{http_code}\n"` -> `200`.
    This proves `/api/` is stripped and routed to the gateway's `/health`.
18. **Angular through Caddy.** `curl -sk https://kaarwan.duckdns.org/ | head -5` shows the app's
    `index.html`; `curl -skI https://kaarwan.duckdns.org/profile` also returns `200` (SPA fallback).
19. **Real client IP end to end (T126 + Caddy).** Send 12 sign-in calls, each with a different forged
    `X-Forwarded-For`:
    `for i in $(seq 1 12); do curl -sk -o /dev/null -w "%{http_code} " -X POST -H "X-Forwarded-For: 9.9.9.$i" https://kaarwan.duckdns.org/api/user/auth/google; done; echo`
    Expect: ten responses that are not 429 (502, since `user-service` is not running), then `429 429`.
    Meaning: Caddy ignored your forged header and the gateway counted all 12 against your real address.
    If you instead never see a 429, the forged values were believed: stop and tell me.
    (Wait a minute before repeating; the window is 60 seconds.)

## Part F - switch to the real certificate (VM)

20. **Production CA.** Remove the staging line, then recreate Caddy with a clean certificate store:
    ```
    sed -i '/^ACME_CA=/d' .env
    docker compose stop caddy && docker compose rm -f caddy
    docker volume rm karwan_caddy_data
    docker compose up -d caddy
    docker compose logs caddy | grep -i -E "obtain|error"
    ```
    Why remove the volume: otherwise Caddy keeps reusing the staging certificate. Do not repeat this loop
    many times: Let's Encrypt production allows only a handful of duplicate certificates per week.
21. **Browser check.** Open `https://kaarwan.duckdns.org`: padlock shown, the Angular app loads, no
    warning. Signing in will fail (no database yet); that is expected.

## Cleanup / stop

- Stop everything: `docker compose down` (the `caddy_data` volume survives, so no new certificate is
  requested next time).
- `docker logout ghcr.io` and revoke the token when you no longer need it.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| `unauthorized` on pull | wrong owner or token scope; token needs `read:packages` |
| `manifest unknown` | `IMAGE_TAG` has no such image; check the Packages page |
| Caddy logs a challenge error | DNS not pointing at the VM, or 80/443 blocked (OCI list or iptables) |
| `caddy` never starts | it waits for `web` and `api-gateway` to be healthy; check `docker compose ps` and their logs |
| `502` on `/api/health` | gateway not healthy yet, or wrong service name in the Caddyfile |
| Out of memory, containers killed | check `free -h`; swap must be on (T112) |
