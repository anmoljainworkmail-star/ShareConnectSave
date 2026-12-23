# Karwan Deployment Runbook

No secrets in this file. Public IPs, OCIDs and region names are identifiers, not secrets.

## Values

| Key | Value |
|---|---|
| OCI home region | ap-hyderabad-1 (Hyderabad), cannot be changed |
| Availability domain | AD-1 (only one in this region) |
| Compartment | karwan |
| VCN / public subnet | karwan-vcn / (subnet name) |
| Instance name (current host) | Karwan-micro (`karwan-vm` is reserved for a future ARM VM) |
| Public name | karwan.duckdns.org -> 129.225.94.34 (DuckDNS, T113; tested 2026-12-07) |
| Instance OCID (current host, Karwan-micro) | ocid1.instance.oc1.ap-hyderabad-1.anuhsljrm5pl2yactxe33mnkhpgl7zhjoz7ydsqtdfarsasa6viwlkc7iiaq |
| Reserved public IP | 129.225.94.34 (reserved as `Karwan-ip`, state ASSIGNED to the VM's private IP) |
| VM login user (initial) | ubuntu |
| SSH private key (local path only) | ~/.ssh/karwan_oci |
| Pay-As-You-Go upgrade? | No. Staying on the Always Free tier only; no card-backed usage, so cost is capped at zero. Trade-off: lowest priority for ARM capacity, so creation may need many retries. |

## Shape and sizing (deviation from the original T111 text)

The ticket assumed 4 OCPU / 24 GB. Oracle's current Always Free documentation says the free ARM allowance is 1,500 OCPU-hours and 9,000 GB-hours per month, which is 2 OCPU / 12 GB running continuously. Target is therefore:

| Setting | Value |
|---|---|
| Image | Canonical Ubuntu 24.04, aarch64 build |
| Shape | VM.Standard.A1.Flex |
| OCPU / memory | 2 / 12 GB (fallback 1 / 6 GB, then resize up) |
| Boot volume | 100 GB (free allowance is 200 GB total, minimum 47 GB) |
| Public IPv4 | Assign at creation, then swap for `karwan-ip` |
| IPv6 | Off |

Consequence for later phases: 12 GB is shared by nine services plus Kafka, MongoDB and Redis, so container memory limits and JVM heap caps are required, not optional.

## Network

| Item | Value |
|---|---|
| VCN CIDR | 10.0.0.0/16 (IPv4 only) |
| Internet gateway | present, with 0.0.0.0/0 route rule from the public subnet |
| Ingress TCP 22 | source: operator public IP /32 (temporary, removed in T114) |
| Ingress TCP 80 | source: 0.0.0.0/0 |
| Ingress TCP 443 | source: 0.0.0.0/0 |
| Source port ranges | always blank (the visitor's port is random) |

If SSH times out later: first check that the operator's current public IP still matches the port 22 rule.

## Capacity retry log

The free ARM pool in the only AD returned "Out of capacity for shape VM.Standard.A1.Flex" at 2 OCPU / 12 GB and at 1 OCPU / 6 GB.

| Date | Shape tried | Result |
|---|---|---|
| 2026-11-25 | A1.Flex 2/12 and 1/6 (console form) | Out of capacity |
| 2026-11-25 | A1.Flex 1/6, 100 GB, via Resource Manager stack Apply | 500 InternalError, Out of host capacity (Plan was clean: 1 resource, the instance only) |

### Automatic retry

`scripts/deploy/retry-apply.sh` re-applies the Resource Manager stack every 10 minutes until the VM is created. It only retries the capacity error and stops on anything else.

```
export STACK_OCID="<stack ocid>"
bash scripts/deploy/retry-apply.sh
```

Prerequisite: OCI CLI installed and configured (`oci setup config`) with an API key uploaded to the OCI user. The private API key stays in `~/.oci/` and is never committed. The machine must stay awake while it runs. Stop with Ctrl+C.

### Decision log (capacity)

- 2026-11-25: retry loop started; roughly 12 attempts in 1.5 hours, all "Out of host capacity".
- 2026-11-26: about 24 hours of attempts with no placement. PAYG and Azure VM both declined. Plan: let the loop run one more day. If still no ARM VM, create a small VM (Oracle E2.1.Micro, x86, 1 GB, Always Free, same VCN/subnet, attach `karwan-ip`) and build the complete CI/CD pipeline against it as a thin vertical slice (Caddy, gateway, one or two services via Compose profiles). Images must then be built for linux/amd64. If an ARM VM lands later, move the reserved IP and the deploy target; the pipeline should read the host from a secret so this is a config change, not a rewrite.

- 2026-12-01: about 590+ attempts over roughly 40 hours with no ARM placement (loop kept classifying every response as capacity or transient). Plan B adopted: build the whole pipeline on an Always Free E2.1.Micro now.

## Plan B: E2.1.Micro host (current target)

| Setting | Value |
|---|---|
| Instance name | karwan-micro (NOT `karwan-vm`, so the ARM retry guard does not mistake it for the ARM VM) |
| Shape | VM.Standard.E2.1.Micro (AMD, 1/8 OCPU burstable, 1 GB) |
| Image | Canonical Ubuntu 24.04, x86_64 (not the aarch64 build) |
| Boot volume | 50 GB (minimum is about 47); total block storage stays under the 200 GB free allowance with a later 100 GB ARM boot volume |
| Public IP | `karwan-ip` (reserved) attached to this VM |
| Expected `uname -m` | x86_64 |
| Images | linux/amd64 |
| Runs | thin slice via Compose profiles (Caddy, gateway, light services). No Kafka, MongoDB or Redis. |

Moving to a bigger host later (ARM VM or any other) must be a config change, not a rewrite:
- Deploy host and user live in CI secrets (`DEPLOY_HOST`, `DEPLOY_USER`), never hardcoded in workflows.
- Image platform is a variable (`PLATFORM=linux/amd64`, later `linux/arm64` or both).
- Compose profiles select what runs (`COMPOSE_PROFILES=slice` now, `full` later).
- The reserved IP is detached from the old VM and attached to the new one; DNS (T113) and the Azure SQL allow-list (T115) keep working because they point at the IP, not the VM.

## Host bootstrap (T112, completed 2026-12-07)

Host: `Karwan-micro`, Ubuntu 24.04 x86_64, 1 GB RAM. Steps were run as `ubuntu` over SSH and verified after a reboot.

| Item | State |
|---|---|
| Swap | 2 GB `/swapfile`, in `/etc/fstab`, `vm.swappiness=10` via `/etc/sysctl.d/99-swappiness.conf` |
| Timezone / patches | UTC; `unattended-upgrades` installed and enabled |
| Deploy user | `deploy`: no password, no sudo, key login only, member of `docker`. Its `authorized_keys` is currently a copy of the operator key; T114 and T121 replace pipeline access with Tailscale SSH |
| App directory | `/opt/karwan`, owned by `deploy` |
| Docker | Engine, CLI, containerd, buildx and compose plugin from Docker's official apt repository |
| Log rotation | `/etc/docker/daemon.json`: `json-file`, `max-size` 10m, `max-file` 3 (applies to containers created after the restart) |
| SSH | `/etc/ssh/sshd_config.d/00-hardening.conf` sets `PasswordAuthentication no` (the `00-` prefix sorts before cloud-init's snippet, and sshd uses the first match) |

### Docker install source

Official apt repository, not Ubuntu's `docker.io` package:

```
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo $VERSION_CODENAME) stable" | sudo tee /etc/apt/sources.list.d/docker.list
sudo apt update
sudo apt -y install docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
```

`dpkg --print-architecture` resolves to `amd64` here and `arm64` on a future ARM VM, so the same commands work on both.

### Host firewall (second layer behind the OCI security list)

Oracle's Ubuntu image ends the INPUT chain with a catch-all REJECT (rule 6 on this host), so the new rules are inserted above it. iptables stops at the first match, so a rule placed after the REJECT would never be reached.

```
sudo iptables -I INPUT 6 -p tcp --dport 80  -m state --state NEW -j ACCEPT
sudo iptables -I INPUT 6 -p tcp --dport 443 -m state --state NEW -j ACCEPT
sudo netfilter-persistent save      # iptables-persistent package; survives reboot
```

Check: `sudo iptables -S INPUT` lists ACCEPT for 80 and 443 above the REJECT. Traffic must pass both this layer and the OCI security list; a mistake in either blocks service.

### Accepted risk: docker group

Membership in the `docker` group is effectively root on this host, because a container can mount the whole disk. This is accepted and documented because only the operator and the deployment pipeline can log in as `deploy`, and `deploy` has no sudo, no password and no other privileges. Mitigations: key-only SSH, and public port 22 is closed in T114 so pipeline access goes through Tailscale.

### Recovery

If SSH access breaks, use the OCI console connection (Compute, instance, Console connection), then fix `/etc/ssh/sshd_config.d/`. If SSH times out from home, first check that the operator's public IP still matches the port 22 security list rule.

## Edge, HTTPS and real client IP (T120, T126)

The concepts (TLS termination, why Caddy, trusted proxies, `172.16.0.0/12`, `X-Forwarded-For`) live in `GLOSSARY.md` (YARP / ASP.NET Core Reverse Proxy section) and README "Concepts I can explain cold". Operational notes only below.

- Confirm the real Docker network range on the VM with `docker network inspect` during T119/T120; if it is not inside `172.16.0.0/12`, change the single env var `ForwardedHeaders__KnownNetworks__0` on the gateway.
- Caddy has no rate limiting by default. T120 keeps Caddy's default timeouts and adds `request_body { max_size }` (env `MAX_REQUEST_BODY`, default 6MB, HTTP 413 beyond it); a volumetric flood cannot be fixed from the VM (Cloudflare in front is the later upgrade).
- Offline validation (no DNS or ports needed), from the repo root in Git Bash: `docker run --rm -e SITE_ADDRESS=example.test -e ACME_EMAIL=you@example.test -v "$(pwd -W)/src/infra/prod/Caddyfile:/etc/caddy/Caddyfile:ro" caddy:2.11.4 caddy validate --config /etc/caddy/Caddyfile` (on Linux use `$(pwd)` instead of `$(pwd -W)`; in Git Bash prefix the command with `MSYS_NO_PATHCONV=1` if the path is mangled).
- First run uses the staging CA: keep `ACME_CA` set to the staging URL in `.env`, run `docker compose --env-file .env -f docker-compose.prod.yml up -d web api-gateway caddy`, and watch `docker compose logs -f caddy` for "certificate obtained successfully". The browser will warn (staging certificates are untrusted); that is expected. To go live, remove `ACME_CA` from `.env`, run `docker volume rm karwan_caddy_data` after `docker compose down`, and bring the stack up again.

**GHCR pull credentials (decide in T121/T123).** The SSH key (CI -> VM) and a GHCR read token (PAT with
`read:packages`; VM -> GHCR) are different credentials. Both can live in GitHub Secrets; CI SSHes in with
the key, runs `docker login ghcr.io` on the VM with the token, then pulls. Alternative: make packages public.

## Cost guardrails

- Budget alert: $1 per month, alerts at 50% and 100% (set up: yes / no)
- Only create resources the console marks Always Free eligible.
- The create form's cost estimate shows list prices and ignores the free allowance; verify real cost in Billing, Cost Analysis after a day or two (free usage should read $0).

## Verification checklist (T111 acceptance)

Current host (Plan B):

- [x] Instance `Karwan-micro` Running, shape VM.Standard.E2.1.Micro
- [x] `ssh -i ~/.ssh/karwan_oci ubuntu@<reserved-ip>` works and `uname -m` prints `x86_64`
- [x] VNIC public IP is the reserved one (IP type shows Reserved)
- [x] Security list shows exactly 22 (operator /32), 80 and 443
- [x] Values table above is filled in
- [x] Budget alert confirmed (2026-12-07)

The original ARM checks (`karwan-vm`, A1.Flex, `uname -m` = `aarch64`) apply only if an ARM VM is created later.
