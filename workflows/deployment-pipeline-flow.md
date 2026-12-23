# Deployment Pipeline Flow (local vs production)

Quick-glance boxes-and-arrows reference for how code becomes a running container, locally and on the Oracle VM. No
prose — if you need the "why," see `.claude/tickets/bonus/T117.md`, `T119.md`, `T120.md`, `T122.md`, `T123.md` and
`GLOSSARY.md` (reverse proxy section). Generated/updated via `/diagram-task`.

## Local (developer laptop)

```mermaid
flowchart LR
    A[copy .env.example to .env] --> B[docker compose build]
    B --> C[per-service Dockerfile<br/>builds image :dev]
    C --> D[docker compose up]
    D --> E[docker-compose.yml<br/>+ override.yml]
    E --> F[containers on Docker Desktop<br/>all ports published]
```

## Production (push to main)

```mermaid
flowchart TD
    subgraph CI [GitHub Actions - ci.yml - DONE T122]
        A[push to main] --> B[changes job<br/>path filters]
        B --> C[test job<br/>no unit tests yet]
        C --> D{service changed?}
        D -- yes --> E[images job<br/>Dockerfile build, matrix]
        D -- no --> F[retag job<br/>same bytes, new tag]
    end

    E --> G[(GHCR<br/>karwan-svc:sha7 + :main)]
    F --> G

    subgraph CD [GitHub Actions - deploy.yml - PLANNED T123]
        H[checkout repo] --> I[SSH key from<br/>production Environment secret]
        I --> J[ssh as deploy user<br/>port 22]
        J --> K[copy src/infra/prod/<br/>to /opt/karwan]
        K --> L[write .env<br/>from PROD_ENV_FILE secret]
        L --> M[run deploy.sh sha7]
    end

    G -. image tag known .-> H

    subgraph VM [Oracle VM - Karwan-micro]
        M --> N[docker login ghcr.io<br/>read token]
        N --> O[docker compose pull<br/>slice images only]
        O --> P[docker compose up -d<br/>docker-compose.prod.yml]
        P --> Q{/api/health ok?}
        Q -- yes --> R[deployed, save .current_tag]
        Q -- no --> S[rollback to .previous_tag]
    end
```

## Production request path (T119 + T120 + T126)

```mermaid
flowchart LR
    A[browser] -->|HTTPS 443| B[Caddy<br/>certificate, decrypt]
    B -->|/ | C[web nginx<br/>Angular files]
    B -->|/api/* prefix stripped<br/>X-Forwarded-For added| D[api-gateway]
    D -->|trusted sender?<br/>172.16.0.0/12| E[rate limit per real client IP]
    E --> F[user-service]
    F --> G[(Azure SQL<br/>deferred T115)]
```

CI never reads `docker-compose.prod.yml` (it only builds from Dockerfiles); the VM never builds anything (compose references pre-built images by SHA). Pre-Tailscale, CD needs port 22 open to the world (key-only); T114 closes it. Caddy (T120), secrets (T121) and `deploy.sh` (T123) are not built yet.
