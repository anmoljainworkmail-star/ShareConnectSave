using System.Threading.RateLimiting;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.HttpOverrides;
using Microsoft.Extensions.Caching.Memory;
using api_gateway.Configuration;
using api_gateway.Infrastructure;
using api_gateway.Middleware;
using api_gateway.RateLimiting;
using api_gateway.Services;

var builder = WebApplication.CreateBuilder(args);

// Global Exception Handling (fix, found during integration testing — same
// shape as user-service's identical registration, T017): every expected
// error path already returns this project's { code, message, traceId }
// envelope explicitly (JwtValidationMiddleware's 401s, RateLimitRejectionHandler's
// 429s). GlobalExceptionHandler is the catch-all for an UNEXPECTED one — an
// unhandled exception anywhere in the pipeline, which previously reached the
// caller as a raw stack trace via ASP.NET Core's built-in exception page.
builder.Services.AddExceptionHandler<GlobalExceptionHandler>();

// Framework requirement (not a behavior change) — same reasoning as
// user-service's identical line: UseExceptionHandler() validates at startup
// that SOMETHING can handle an unhandled exception. AddProblemDetails()
// registers IProblemDetailsService to satisfy that check, but
// GlobalExceptionHandler.TryHandleAsync always returns true (it fully writes
// the response itself), so ProblemDetails' RFC 7807 shape is never actually
// produced by this gateway.
builder.Services.AddProblemDetails();

// No Hardcoded Config: builder.Configuration already reads appsettings.json,
// appsettings.{Environment}.json and environment variables in that order, so
// Docker Compose can override any ReverseProxy value at deploy time without a
// code change or rebuild.
builder.Configuration.AddEnvironmentVariables();

// API Gateway pattern + Dependency Inversion (D in SOLID): the gateway depends
// on the *shape* of a route/cluster config, not on hardcoded knowledge of
// where each of the 8 downstream services lives. LoadFromConfig binds the
// "ReverseProxy" section (Routes + Clusters) from appsettings.json. Adding a
// 9th service later means adding config, not touching this file — that's the
// Open/Closed Principle in practice: the routing engine here never changes.
builder.Services.AddReverseProxy()
    .LoadFromConfig(builder.Configuration.GetSection("ReverseProxy"));

// Dependency Inversion (D in SOLID): bind the "Jwt" section once, here, into a
// typed JwtOptions. JwksService and JwtValidationMiddleware then depend on
// IOptions<JwtOptions>, never on IConfiguration or a literal string — the
// same reason ReverseProxy config is bound instead of read ad-hoc above.
builder.Services.Configure<JwtOptions>(builder.Configuration.GetSection(JwtOptions.SectionName));

// CORS (fix, found running the Angular PWA against this gateway for the
// first time, T063): the browser enforces same-origin on any fetch/XHR, so
// the Angular dev server (http://localhost:4200) calling this gateway
// (http://localhost:8080) needs an explicit Access-Control-Allow-Origin
// response header or the browser blocks the response before JS ever sees
// it — regardless of whether the gateway itself would have accepted the
// request. No Hardcoded Config: the allowed origin list is bound from the
// "Cors" section (empty in appsettings.json, "http://localhost:4200" in
// appsettings.Development.json), not written here, so production never
// inherits a localhost origin by accident.
var corsOptions = builder.Configuration.GetSection(CorsOptions.SectionName).Get<CorsOptions>() ?? new CorsOptions();
builder.Services.AddCors(options =>
{
    options.AddDefaultPolicy(policy => policy
        .WithOrigins(corsOptions.AllowedOrigins)
        .AllowAnyHeader()
        .AllowAnyMethod()
        // SignalR (notification + chat hubs): the JS client's negotiate POST
        // is sent with withCredentials=true by default, so the browser demands
        // "Access-Control-Allow-Credentials: true" on the response or it blocks
        // it as a CORS failure -- even though the Origin itself is allowed.
        // Why this is safe: the spec forbids AllowCredentials combined with a
        // wildcard origin, and WithOrigins above is an explicit allow-list, so
        // credentials are only ever granted to origins we named.
        .AllowCredentials());
});

// Typed HttpClient: lets the framework own HttpClient pooling/DNS-refresh
// lifetime instead of JwksService holding a single long-lived instance itself
// (the classic "new HttpClient() per call" / socket-exhaustion pitfall this
// factory pattern exists to avoid).
builder.Services.AddHttpClient<IJwksService, JwksService>();

// Memory Cache for rate limiter partition registry: required for bounded memory
// growth (sliding expiration disposes expired limiters). IMemoryCache is a built-in
// service; we just need to register it.
builder.Services.AddMemoryCache();

// Dependency Inversion (D in SOLID): depend on the interface, not the concrete class.
// This registry instance is used both inside AddRateLimiter's policies below (to make
// the actual accept/reject decision) and injected into RateLimitHeadersMiddleware (to
// read X-RateLimit-Remaining) — see RateLimitPartitionRegistry.cs for why the SAME
// instance must be used in both places. Registering as singleton guarantees this.
builder.Services.AddSingleton<IRateLimitPartitionRegistry>(sp =>
    new RateLimitPartitionRegistry(sp.GetRequiredService<IMemoryCache>()));

builder.Services.AddRateLimiter(options =>
{
    // Ticket spec: 429, not the framework's default 503, on every rejection —
    // a client that got throttled needs to know it can retry, not that the
    // service is down.
    options.RejectionStatusCode = StatusCodes.Status429TooManyRequests;
    options.OnRejected = RateLimitRejectionHandler.HandleAsync;

    // API Gateway pattern: GlobalLimiter runs first, on every single request
    // this gateway receives, regardless of route — the one place abuse from a
    // misbehaving client gets caught no matter which of the 8 services it's
    // aimed at. Sliding window (vs. the fixed windows below): smooths out
    // burst-at-boundary abuse across the whole client base rather than
    // resetting cleanly every 60s, which a client could otherwise time.
    options.GlobalLimiter = PartitionedRateLimiter.Create<HttpContext, string>(httpContext =>
        httpContext.RequestServices.GetRequiredService<IRateLimitPartitionRegistry>()
            .GetSlidingWindowPartition(
                RateLimitPolicies.GlobalPolicy,
                RateLimitPolicies.ResolveIpKey(httpContext),
                permitLimit: RateLimitPolicies.GlobalPolicyPermitLimit,
                window: RateLimitPolicies.GlobalPolicyWindow,
                segmentsPerWindow: RateLimitPolicies.GlobalPolicySegmentsPerWindow));

    // Named policies (as opposed to GlobalLimiter above): these are only enforced
    // where a route explicitly opts in. Wiring is config-driven — see the
    // "RateLimiterPolicy" field on the two new routes in appsettings.json — not
    // hardcoded to an endpoint here, consistent with how ReverseProxy routing
    // itself is config-driven (Open/Closed: adding a route's policy is a config
    // change, not a code change).
    options.AddPolicy<string>(RateLimitPolicies.ConnectionRequestPolicy, httpContext =>
        httpContext.RequestServices.GetRequiredService<IRateLimitPartitionRegistry>()
            .GetFixedWindowPartition(
                RateLimitPolicies.ConnectionRequestPolicy,
                RateLimitPolicies.ResolveUserIdKey(httpContext),
                permitLimit: 10,
                window: TimeSpan.FromMinutes(1)));

    options.AddPolicy<string>(RateLimitPolicies.OtpSendPolicy, httpContext =>
        httpContext.RequestServices.GetRequiredService<IRateLimitPartitionRegistry>()
            .GetFixedWindowPartition(
                RateLimitPolicies.OtpSendPolicy,
                RateLimitPolicies.ResolvePhoneKey(httpContext),
                permitLimit: 5,
                window: TimeSpan.FromMinutes(10)));

    // Follow-up (post-T013 review): closes the login-flood gap noted below — a
    // public route with no dedicated policy was only ever caught by GlobalPolicy's
    // much looser 100/min-per-IP ceiling. Partitioned by IP, not X-User-Id, since
    // this route runs before any identity exists (that's precisely why it's public).
    options.AddPolicy<string>(RateLimitPolicies.GoogleAuthPolicy, httpContext =>
        httpContext.RequestServices.GetRequiredService<IRateLimitPartitionRegistry>()
            .GetFixedWindowPartition(
                RateLimitPolicies.GoogleAuthPolicy,
                RateLimitPolicies.ResolveIpKey(httpContext),
                permitLimit: 10,
                window: TimeSpan.FromMinutes(1)));

    // T063: closes the same login-flood-shaped gap GoogleAuthPolicy closes
    // above, for the other public, pre-identity, token-minting route this
    // platform now has - see RateLimitPolicies.RefreshTokenPolicy's comment.
    // Partitioned by IP, same as GoogleAuthPolicy: this route is public
    // specifically because the caller's identity can't be trusted yet (its
    // access token is expired, its refresh token hasn't been validated
    // until inside user-service), so X-User-Id isn't a safe partition key
    // here either.
    options.AddPolicy<string>(RateLimitPolicies.RefreshTokenPolicy, httpContext =>
        httpContext.RequestServices.GetRequiredService<IRateLimitPartitionRegistry>()
            .GetFixedWindowPartition(
                RateLimitPolicies.RefreshTokenPolicy,
                RateLimitPolicies.ResolveIpKey(httpContext),
                permitLimit: 10,
                window: TimeSpan.FromMinutes(1)));
});

// Trust boundary (T126): which senders may tell us "the real visitor's address
// is X". Options are bound from the "ForwardedHeaders" section (default
// 172.16.0.0/12 in appsettings.json, overridable via env var
// ForwardedHeaders__KnownNetworks__0) and applied inside the
// ForwardedHeadersOptions configuration below.
var trustedProxyOptions = builder.Configuration.GetSection(TrustedProxyOptions.SectionName).Get<TrustedProxyOptions>()
    ?? new TrustedProxyOptions();

builder.Services.Configure<ForwardedHeadersOptions>(options =>
{
    // Only these two headers are honoured; X-Forwarded-Host is deliberately
    // left out (nothing here needs it, and believing it widens the attack surface).
    options.ForwardedHeaders = ForwardedHeaders.XForwardedFor | ForwardedHeaders.XForwardedProto;

    // ForwardLimit stays at its default of 1: exactly one proxy hop (Caddy)
    // sits in front of the gateway, so only the last entry Caddy appended is
    // believed. Raising it would let a client's own forged entries through.
    trustedProxyOptions.ApplyTo(options);
});

var app = builder.Build();

// The receptionist's phone. Picture the gateway as a manager who only ever
// talks to visitors through a receptionist (Caddy). The receptionist phones
// in "Alice is here", so the manager never sees Alice directly - without help
// every call looks like it came from the receptionist's extension, and a
// "max 10 calls a minute per caller" rule would lump every visitor together.
// X-Forwarded-For is the receptionist saying who is really in the lobby.
//
// Why the trusted list matters: anyone can phone the manager and claim "I'm
// the receptionist, and Bob is in the lobby". The manager must believe that
// message only if the call really comes from the receptionist's own
// extension (KnownNetworks/KnownProxies); from anyone else it is ignored, so
// a client cannot forge its way into a fresh rate-limit bucket. The trusted
// range is a deliberately narrow private Docker range, not "trust everyone":
// in production the gateway publishes no host port (T119), so only containers
// on the internal networks can reach it at all.
//
// Why order matters (Chain of Responsibility): this rewrites
// HttpContext.Connection.RemoteIpAddress and Request.Scheme. Every later
// middleware that reads those (CORS, rate-limit headers, JWT validation, the
// rate limiter's IP partition key) must see the corrected values, so this has
// to be the very first link in the chain - even before the exception handler.
// Requests carrying no forwarded headers pass through untouched, so local
// direct calls keep the socket address as before.
app.UseForwardedHeaders();

// Registered as early as possible in the pipeline so it wraps every
// downstream middleware/proxy call — see the AddExceptionHandler
// registration above for why this exists. No options object here, same
// reasoning as user-service's identical call: passing one is what wires in
// the framework's ProblemDetails fallback path, and GlobalExceptionHandler
// is meant to be the one and only thing that runs.
app.UseExceptionHandler();

// Must run before JWT validation / rate limiting / proxying: a CORS
// preflight (OPTIONS) request carries no Authorization header and isn't a
// "real" call the rate limiter should count, so CORS has to be resolved —
// and, for a disallowed origin, the request short-circuited — before any
// later middleware gets a chance to 401/429/forward it.
app.UseCors();

// X-RateLimit-Remaining headers must register their Response.OnStarting callback
// BEFORE any middleware that writes a response (including JwtValidationMiddleware's
// 401) — OnStarting fires exactly once, right before headers commit, on all response
// paths alike. So RateLimitHeaders runs first.
app.UseRateLimitHeaders();

// Middleware Chain: JWT validation runs after rate-limit headers are armed, so that
// 401 responses inherit the X-RateLimit-Remaining header. It still runs before
// UseRateLimiter() itself, for the reason noted below.
app.UseJwtValidation();

// Must run before UseRateLimiter(): the OTP policy's partition key (phone number)
// is read out of the request body here and cached on HttpContext.Items, because
// the rate limiter's partitioner callback is synchronous and can't itself await
// a body read. See OtpPhoneNumberBufferingMiddleware for the buffering/rewind
// details that keep the body intact for YARP to forward downstream afterward.
app.UseOtpPhoneNumberBuffering();

app.UseRateLimiter();

// Config-driven proxying: every request either matches one of the 8 routes in
// appsettings.json and gets forwarded to its cluster, or matches nothing and
// falls through to ASP.NET Core's default 404 — no MapFallback/catch-all is
// registered here on purpose, so unmatched routes aren't swallowed before
// YARP (or the framework) gets to return that 404.
app.MapReverseProxy();

// Healthcheck as a Dependency Gate (T014): Docker Compose's healthcheck on this
// container polls this route to decide when the gateway is "up," the same way
// it already gates sqlserver/mongodb/kafka/redis before any dependent service
// is allowed to start. Deliberately shallow — liveness only ("is the process
// accepting HTTP"), not readiness of the 8 downstream services it proxies to.
// A deep check here would make the gateway's own health flap whenever any one
// downstream service is briefly unhealthy, which is a problem for that
// service's own healthcheck to own, not this one's.
app.MapGet("/health", () => Results.Ok());

app.Run();
