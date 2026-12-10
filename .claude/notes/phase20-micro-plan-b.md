# Phase 20 Plan B: Always Free E2.1.Micro host (decided 2026-12-03)

Why: ~590 launch attempts over ~40 h for the free ARM VM (A1.Flex) in ap-hyderabad-1 all failed with
"Out of host capacity". PAYG and an Azure VM were declined. The pipeline is built on a small x86 host
now; a bigger host later must be a CONFIG CHANGE, not a rewrite.

## Facts (verified 2026-12-03)

- Host: instance `Karwan-micro`, shape `VM.Standard.E2.1.Micro` (AMD, 1/8 OCPU burstable, 1 GB),
  Ubuntu 24.04 x86_64, 50 GB boot volume, login user `ubuntu`.
- Reserved IP `Karwan-ip` = 129.225.94.34 attached; SSH works; `uname -m` prints x86_64.
- Compartment `karwan`, VCN `Karwan-vcn`, public subnet `public subnet-Karwan-vcn`, security list:
  22 from the operator /32, 80 and 443 from anywhere.
- ARM VM stays available as a future upgrade via scripts/deploy/retry-launch.sh (name `karwan-vm`,
  deliberately different from `Karwan-micro`).

## Design contract (apply to every ticket and to SPECS.md Phase 20)

1. **Architecture is a variable.** Default image platform is `linux/amd64`. Keep the multi-arch-capable
   Dockerfile shape (build stage on `$BUILDPLATFORM`, runtime stage on `$TARGETPLATFORM`) so `linux/arm64`
   still works later. CI variable `PLATFORMS` defaults to `linux/amd64`; adding `linux/arm64` is opt-in
   (and only then needs QEMU). Remove "ARM64 only" / "aarch64" / "arm64 required" language; replace with
   "amd64 now, arm64 later by changing PLATFORMS". `uname -m` expectations become `x86_64`.
   EF migrations bundle RID becomes a variable (`linux-x64` now).
2. **What runs is a variable.** Compose profiles select it:
   - Always-on (no profile, the "slice"): `caddy`, `web`, `api-gateway`, `user-service`.
   - `full` profile: discovery, connection, chat, rating, notification, report, admin, kafka, kafka-init,
     mongodb, redis. Not started on the Micro.
   - `jobs` profile: `user-service-migrate` (unchanged).
   - `COMPOSE_PROFILES` is read from the deploy environment (`.env`): `` (empty) on the Micro, `full` on a
     bigger host. One compose file serves both.
   - Services outside the slice keep their exact service names (gateway config hardcodes them).
3. **Deploy target is a variable.** `DEPLOY_HOST` (reserved IP now; Tailscale name after T114), `DEPLOY_USER`
   are CI environment secrets/variables, never hardcoded in workflows or scripts. Moving hosts = change
   those, move the reserved IP, re-run the same pipeline.
4. **Memory for 1 GB (starting values, tune with `docker stats`).** Host: 2 GB swap file, swappiness 10;
   OS + Docker daemon about 300-400 MB. `mem_limit` (variables with these defaults): caddy 48m,
   web 32m, api-gateway 160m, user-service 224m (sum about 464m). The migration job (about 256m) is
   transient: run it while swap is available and note the OOM risk; never run Kafka/Mongo/Redis here.
   .NET: cap with `DOTNET_GCHeapHardLimit` / workstation GC. Never build images on the VM (1/8 OCPU):
   CI builds, the VM only pulls from GHCR.
5. **Kafka is absent on the Micro.** CORRECTION (verified in code 2026-12-03): user-service has NO outbox.
   `KafkaUserVerifiedEventPublisher` calls `IProducer.Produce(...)` directly (fire-and-forget, a local
   enqueue that does not block the request); a failed delivery is only written to the error log by the
   delivery-report callback, and the event is lost (the class comment says the outbox for this producer
   is Phase 14's job). So on the Micro: requests keep working, `user.verified` events are dropped, and the
   log shows "Failed to publish UserVerifiedEvent..." after librdkafka's message timeout. That is expected
   and acceptable on the slice, not a defect. Any ticket that wires user-service to Kafka must make
   `depends_on: kafka` conditional on the `full` profile. T116 still records the check that the service
   starts and its health check passes with no broker.
6. **Azure SQL is unchanged.** Allow-list is the reserved IP 129.225.94.34. Only the user DB is exercised by
   the slice; the other three can still be created.
7. **CI builds all nine services (proves the pipeline) but CD deploys only what `COMPOSE_PROFILES` selects.**
   Health gating and auto-rollback cover only started services.
8. **T124 verification on the slice:** valid HTTPS cert on the DuckDNS name, `web` loads, gateway `/health`
   OK through Caddy, user-service reachable through the gateway and talking to Azure SQL, a stub-OTP login
   works (OTP in the container log), a deliberately broken deploy auto-rolls back. Kafka-dependent
   flows (chat, notifications, discovery, ratings) are explicitly out of scope until the `full` profile.
9. **T125 backups/monitoring:** only user-photos and Azure SQL matter on the slice; Mongo/Kafka backup tasks
   apply when `full` is enabled. Add memory/swap monitoring (OOM kills are the main 1 GB failure mode).
10. Keep ticket IDs, files, titles' IDs and dependency graph unchanged. Titles may be adjusted when
    "ARM64" is in them (T118 -> "Multi-Arch-Ready Dockerfiles"). Do not change task status fields.
    Keep teaching comments and the "why" style. No emojis. No new test files.
