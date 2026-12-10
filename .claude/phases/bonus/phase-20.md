# Phase 20 — Oracle Cloud Deployment (Bonus, beyond the original 96 tasks)

**Goal:** Take Karwan from "runs on the Tech Lead's laptop" to a public HTTPS URL
(`karwan.duckdns.org`) that updates automatically on every push to `main`, using only free tiers:
OCI Always Free (the x86 E2.1.Micro VM, 1 GB), Azure SQL free offer for the four SQL-backed databases
(SQL Server needs more RAM than the host has and has no ARM64 image), DuckDNS + Caddy for the name and
automatic TLS, GitHub Actions + GHCR for CI, and Tailscale so CD reaches the VM without exposing SSH.
Tickets marked [MANUAL] are console steps the Tech Lead runs by hand (skip `/start-task`); [CODE]
tickets use the normal flow.

**Plan B (2026-12-03):** the free ARM VM could not be placed (about 590 launch attempts over about 40
hours in ap-hyderabad-1, all "Out of host capacity"; PAYG and an Azure VM declined), so the whole
pipeline is built against the Micro host and deploys a thin slice (Caddy, `web`, `api-gateway`,
`user-service`). Architecture (`PLATFORMS`, default `linux/amd64`), what runs (`COMPOSE_PROFILES`:
empty now, `full` later) and the deploy target (`DEPLOY_HOST`/`DEPLOY_USER`) are variables, so a bigger
host later is a config change, not a rewrite. Contract and details: `.claude/notes/phase20-micro-plan-b.md`
and the Phase 20 intro in SPECS.md.

**Tasks in order:**
| ID | Title | Skills |
|----|-------|--------|
| T111 | [MANUAL] OCI Account, Network & Host VM | — |
| T112 | [MANUAL] VM Bootstrap: Docker, Deploy User, Host Firewall | — |
| T113 | [MANUAL] DuckDNS Name | — |
| T114 | [MANUAL] Tailscale Private Admin Path (Close Public SSH) | — |
| T115 | [MANUAL] Azure SQL Free Databases | — |
| T116 | [CODE] Cloud Database Resilience & Migration Job | java-spring-boot dotnet-mvc-controllers |
| T117 | [CODE] Frontend Container (nginx) & Cloud Build Configuration | angular-pwa |
| T118 | [CODE] Multi-Arch-Ready Dockerfiles | — |
| T119 | [CODE] Production Compose Stack | — |
| T120 | [CODE] Caddy Edge Proxy & Automatic TLS | — |
| T121 | [MANUAL] GitHub Repo, Environment, Secrets & GHCR Access | — |
| T122 | [CODE] CI Workflow (Test, Build, Push to GHCR) | — |
| T123 | [CODE] CD Workflow & Deploy Script (Health-Gated, Auto-Rollback) | — |
| T124 | [MANUAL] First Deploy, Go Public & End-to-End Verification | — |
| T125 | [MANUAL + CODE] Backups, Monitoring & Cost Guardrails | — |
| T126 | [CODE] Gateway Real Client IP Behind Caddy | dotnet-mvc-controllers |

**Phase complete when:** `https://karwan.duckdns.org` loads over a browser-trusted certificate from
the public internet and the slice (edge + user-service against Azure SQL) works end to end; a push to
`main` reaches production with no manual step; a failing deploy rolls itself back; only ports 80 and
443 are open on the VM's public IP (SSH only over Tailscale); nightly backups of what runs exist and a
restore has been rehearsed. Running the remaining services (`COMPOSE_PROFILES=full`) needs a bigger host
and is out of this phase's acceptance.
