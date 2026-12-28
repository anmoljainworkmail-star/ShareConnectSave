using Confluent.Kafka;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using user_service.Configuration;
using user_service.Contracts;
using user_service.Events;
using user_service.Infrastructure;
using user_service.Repositories;
using user_service.Repositories.Interfaces;
using user_service.Services;
using user_service.Services.Interfaces;

var builder = WebApplication.CreateBuilder(args);

// MVC Controllers (switched from Minimal API endpoint-mapping): AddControllers()
// registers ASP.NET Core's controller discovery + action invocation pipeline -
// this is the .NET equivalent of Spring Boot's component scan picking up
// @RestController classes, just explicit instead of classpath scanning.
builder.Services.AddControllers()
    .ConfigureApiBehaviorOptions(opt =>
    {
        // Model Validation Error Envelope (fix): [ApiController] automatically
        // returns ValidationProblemDetails on model binding/validation failure
        // (e.g. malformed JSON). This factory replaces that with this service's
        // standard {code, message, traceId} ErrorResponse shape — AuthController,
        // OtpController, UserProfileController all depend on it for consistent
        // error handling.
        opt.InvalidModelStateResponseFactory = ctx => new BadRequestObjectResult(
            new ErrorResponse("INVALID_REQUEST", "Request body is malformed or missing required fields.", ctx.HttpContext.TraceIdentifier));
    });

// Global Exception Handling (fix): every controller action already returns
// the project's {code, message, traceId} error envelope explicitly for
// EXPECTED failures (bad input, wrong OTP, lockout). GlobalExceptionHandler
// (Infrastructure/GlobalExceptionHandler.cs) is the catch-all for UNEXPECTED
// ones — an unhandled exception anywhere in the pipeline. Without it,
// ASP.NET Core's default behaviour is either the developer-exception-page
// (which can leak internals like SQL parameter values — e.g. a phone
// number — straight into the response in Development) or a bare empty 500
// in Production, neither of which matches the shape every other error
// response in this service already promises. IExceptionHandler (rather than
// AddProblemDetails' RFC 7807 shape) is what lets this handler write the
// SAME ErrorResponse record every other error path already uses.
builder.Services.AddExceptionHandler<GlobalExceptionHandler>();

// Framework requirement (not a behavior change): ASP.NET Core's
// UseExceptionHandler() middleware validates at startup that SOMETHING can
// handle an unhandled exception - either an explicit ExceptionHandlingPath/
// ExceptionHandler, an IProblemDetailsService, or a registered
// IExceptionHandler. AddProblemDetails() registers IProblemDetailsService,
// satisfying that startup check - but GlobalExceptionHandler.TryHandleAsync
// always returns true (it fully writes the response itself and never falls
// through), so IProblemDetailsService's RFC 7807 shape is never actually
// produced by this service. This line exists purely to satisfy the
// middleware's constructor validation, not to change what a client receives.
builder.Services.AddProblemDetails();

// No Hardcoded Config: the connection string never appears as a literal here
// or in appsettings.json. builder.Configuration.GetConnectionString("UserDb")
// resolves to configuration key "ConnectionStrings:UserDb", which ASP.NET
// Core's environment-variable provider binds from an env var literally named
// ConnectionStrings__UserDb (double underscore is the documented separator
// for nested keys). Same env var name AppDbContextFactory already reads for
// `dotnet ef` — one source of truth for both design-time and run-time.
//
// T116 - Retry with backoff (transient fault handling): the cloud database is
// an Azure SQL free database that pauses when idle and takes 30-60 s to resume,
// so the first connection after a quiet spell can fail or time out. EF Core's
// SqlServer execution strategy re-runs the failed command after a growing
// delay; it only retries errors SQL Server classifies as transient (database
// resuming, throttling, network blip), never permanent ones (bad login,
// missing table), so it cannot hide a real bug. This is the .NET counterpart of
// the Resilience4j Decorator in discovery-service. The three numbers come from
// IOptions<DatabaseResilienceOptions> (Dependency Inversion + twelve-factor
// config), validated at startup so a bad value stops the boot instead of
// silently disabling the protection. Trade-off to know: a retrying strategy
// makes EF reject a user-started BeginTransaction()/TransactionScope unless it
// is wrapped in CreateExecutionStrategy().Execute(...) - user-service has none
// today (grep checked at T116), so enabling it is safe; a future transaction
// must use the strategy wrapper.
builder.Services.AddOptions<DatabaseResilienceOptions>()
    .Bind(builder.Configuration.GetSection(DatabaseResilienceOptions.SectionName))
    .ValidateDataAnnotations()
    .ValidateOnStart();

builder.Services.AddDbContext<AppDbContext>((serviceProvider, options) =>
{
    var resilience = serviceProvider.GetRequiredService<IOptions<DatabaseResilienceOptions>>().Value;

    options.UseSqlServer(
        builder.Configuration.GetConnectionString("UserDb")
            ?? throw new InvalidOperationException("ConnectionStrings__UserDb is not set"),
        sql =>
        {
            sql.EnableRetryOnFailure(
                maxRetryCount: resilience.MaxRetryCount,
                maxRetryDelay: TimeSpan.FromSeconds(resilience.MaxRetryDelaySeconds),
                errorNumbersToAdd: null);
            sql.CommandTimeout(resilience.CommandTimeoutSeconds);
        });
});

// Dependency Inversion (SOLID D): endpoints (T016+) will ask the DI container
// for IUserRepository/IOtpRepository/IIdentityVerificationRepository, never
// for the concrete EF classes below — this is the one place that binds the
// abstraction to today's SQL Server implementation.
builder.Services.AddScoped<IUserRepository, UserRepository>();
builder.Services.AddScoped<IOtpRepository, OtpRepository>();
builder.Services.AddScoped<IIdentityVerificationRepository, IdentityVerificationRepository>();

// Dependency Inversion (D in SOLID): bind the "Jwt" section once, here, into
// a typed JwtIssuerOptions - JwtIssuer then depends on IOptions<JwtIssuerOptions>,
// never on IConfiguration directly. Mirrors api-gateway's identical pattern
// for its own JwtOptions (T012).
builder.Services.Configure<JwtIssuerOptions>(builder.Configuration.GetSection(JwtIssuerOptions.SectionName));

// T017: same Dependency Inversion pattern as JwtIssuerOptions above -
// OtpService depends on IOptions<OtpOptions>, never on IConfiguration or a
// literal lockout-minutes constant.
builder.Services.Configure<OtpOptions>(builder.Configuration.GetSection(OtpOptions.SectionName));

// T018: same Dependency Inversion pattern again - ProfilePhotoStorageService
// depends on IOptions<ProfilePhotoOptions>, never a literal storage path.
builder.Services.Configure<ProfilePhotoOptions>(builder.Configuration.GetSection(ProfilePhotoOptions.SectionName));

// T019: same Dependency Inversion pattern again - AzureFaceMatchService
// depends on IOptions<AzureFaceOptions>, never reads config keys ad hoc.
// Harmless to bind even in stub mode (IDENTITY_VERIFY_STUB=true) - the
// values are simply never read, since StubFaceMatchService is what gets
// registered as IFaceMatchService below in that case.
builder.Services.Configure<AzureFaceOptions>(builder.Configuration.GetSection(AzureFaceOptions.SectionName));

// Typed HttpClient (T016): lets the framework own HttpClient pooling/DNS-refresh
// lifetime for calls to Google's tokeninfo endpoint, instead of GoogleTokenValidator
// holding a single long-lived HttpClient itself - same reasoning as api-gateway's
// AddHttpClient<IJwksService, JwksService>() in T012.
builder.Services.AddHttpClient<IGoogleTokenValidator, GoogleTokenValidator>();

// Strategy (classic pattern) + Dependency Inversion (SOLID D) + Open/Closed
// (SOLID O): the ONE place that decides which OTP delivery channels are
// enabled, selected once at startup by OTP_CHANNELS - a comma list of "email"
// and/or "sms" (default "email"). Never an "if (isDev)" branch inside
// OtpService or the controller. Email is the primary channel because Twilio
// trial accounts reject free-form SMS to +91 numbers outright (error 572006,
// an India TRAI/DLT compliance restriction, not a code bug); the SMS channel
// stays fully wired so enabling it later is OTP_CHANNELS=email,sms (or sms)
// with no code change. Reading a flat env var directly here (not via an
// IOptions<T> section) is a composition-root concern only, same category as
// IDENTITY_VERIFY_STUB below.
var otpChannels = (builder.Configuration["OTP_CHANNELS"] ?? "email")
    .Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
    .Select(c => c.ToLowerInvariant())
    .Distinct()
    .ToList();

// Fail Fast: a typo like "emial" must stop startup, not silently leave every
// OTP request with no channel to deliver through.
var unknownChannels = otpChannels.Where(c => c is not ("email" or "sms")).ToList();
if (otpChannels.Count == 0 || unknownChannels.Count > 0)
{
    throw new InvalidOperationException(
        $"OTP_CHANNELS must be a comma list of 'email' and/or 'sms'; got '{builder.Configuration["OTP_CHANNELS"]}'.");
}

// Each channel's dependencies are registered ONLY when that channel is
// enabled: TwilioClient and SmtpEmailSender both throw on a missing
// credential, so registering them unconditionally would force you to
// configure a provider you have deliberately switched off.
if (otpChannels.Contains("email"))
{
    // Same stub idea TWILIO_STUB gives SMS: EMAIL_STUB=true logs the message
    // instead of sending, for CI and offline dev.
    var emailStub = string.Equals(
        builder.Configuration["EMAIL_STUB"],
        "true",
        StringComparison.OrdinalIgnoreCase);

    if (emailStub)
    {
        builder.Services.AddScoped<IEmailSender, LoggingEmailSender>();
    }
    else
    {
        builder.Services.AddScoped<IEmailSender, SmtpEmailSender>();
    }

    builder.Services.AddScoped<IOtpDeliveryChannel, EmailOtpChannel>();
}

if (otpChannels.Contains("sms"))
{
    var twilioStub = string.Equals(
        builder.Configuration["TWILIO_STUB"],
        "true",
        StringComparison.OrdinalIgnoreCase);

    if (twilioStub)
    {
        builder.Services.AddScoped<ITwilioClient, StubTwilioClient>();
    }
    else
    {
        // Typed HttpClient (T017): same pooling/DNS-refresh reasoning as
        // IGoogleTokenValidator above - a single call to Twilio's REST API, no
        // SDK package added (see TwilioClient's class comment for why).
        builder.Services.AddHttpClient<ITwilioClient, TwilioClient>();
    }

    builder.Services.AddScoped<IOtpDeliveryChannel, SmsOtpChannel>();
}

// Typed HttpClient (T019): same pooling/DNS-refresh reasoning as
// IGoogleTokenValidator/ITwilioClient above - IdentityVerificationService
// never touches HttpClient directly, only IBasePhotoDownloadService, to
// fetch whatever photo_url already points at.
builder.Services.AddHttpClient<IBasePhotoDownloadService, BasePhotoDownloadService>();

// Strategy (classic pattern, per CLAUDE.md's pattern table) + Dependency
// Inversion (SOLID D) + Open/Closed (SOLID O): this is the ONE place that
// decides which IFaceMatchService implementation is wired in, selected once
// at startup by the IDENTITY_VERIFY_STUB env flag - never an "if (isDev)"
// branch inside IdentityVerificationService or the controller. Reading a
// flat env var directly here (rather than via an IOptions<T> section) is a
// composition-root concern only, same category as the ProfilePhotoOptions/
// AzureFaceOptions binding above it, not the "ad hoc Environment.GetEnvironmentVariable
// inside a service" pattern this project's config rule warns against - the
// flag never leaves this one line.
var identityVerifyStub = string.Equals(
    builder.Configuration["IDENTITY_VERIFY_STUB"],
    "true",
    StringComparison.OrdinalIgnoreCase);

if (identityVerifyStub)
{
    builder.Services.AddScoped<IFaceMatchService, StubFaceMatchService>();
}
else
{
    builder.Services.AddHttpClient<IFaceMatchService, AzureFaceMatchService>();
}

// Dependency Inversion (D in SOLID): OtpController asks the DI container for
// IOtpService, never for the concrete OtpService class.
builder.Services.AddScoped<IOtpService, OtpService>();

// T018: Dependency Inversion (D in SOLID) + Strategy - UserProfileService
// asks for IProfilePhotoStorageService, never for the concrete local-disk
// class. This is the one line that would change to swap in a real object
// store later (see ProfilePhotoStorageService's class comment).
builder.Services.AddScoped<IProfilePhotoStorageService, ProfilePhotoStorageService>();

// Fix: Dependency Inversion (D in SOLID) - UserProfileController asks for
// IUserProfileService, never AppDbContext/IUserRepository/IJwtIssuer
// directly. Every profile business rule (validation, the reissue-on-claim-
// change decision, photo constraints) lives behind this one interface, the
// same shape IOtpService already gave OtpController.
builder.Services.AddScoped<IUserProfileService, UserProfileService>();

// T102: Dependency Inversion (D in SOLID) — UserProfileController asks for
// IAdminAccountService, never AppDbContext/IUserRepository directly, same
// shape as IUserProfileService immediately above. Registered as its own
// interface/class, not folded into IUserProfileService's registration, for
// Single Responsibility — see IAdminAccountService's own class comment.
builder.Services.AddScoped<IAdminAccountService, AdminAccountService>();

// T019: Dependency Inversion (D in SOLID) - IdentityVerificationController
// asks for IIdentityVerificationService, never AppDbContext/IUserRepository/
// IFaceMatchService directly. Every identity-verification business rule
// (the photo_url precondition, the audit-row write, the badge flip) lives
// behind this one interface, the same shape IUserProfileService/IOtpService
// already gave their controllers.
builder.Services.AddScoped<IIdentityVerificationService, IdentityVerificationService>();

// Singleton (via DI container, classic pattern from CLAUDE.md's pattern table):
// exactly one RSA keypair for this process's lifetime - see JwtIssuer's own
// comment for why Scoped/Transient here would silently break gateway-side
// JWKS caching.
// Registered before IJwtIssuer: JwtIssuer takes IRoleResolver in its constructor.
builder.Services.Configure<AdminRoleOptions>(builder.Configuration.GetSection(AdminRoleOptions.SectionName));
builder.Services.AddSingleton<IRoleResolver, ConfigRoleResolver>();
builder.Services.AddSingleton<IJwtIssuer, JwtIssuer>();

// T020: No Hardcoded Config - a single external-system bootstrap address is
// read as a flat key (same category as TwilioClient's TWILIO_ACCOUNT_SID
// reads), not a structured IOptions<T> section like JwtIssuerOptions/
// OtpOptions above - there is only one value here, not a group of related
// settings that benefit from a typed options class.
//
// T116 - Graceful degradation (a missing OPTIONAL dependency must be a log
// line, not a crash): this used to throw when KAFKA_BOOTSTRAP was unset, which
// turned "no message broker" into "the whole service, including login, will
// not start". The deployed slice (Plan B, 1 GB host) deliberately runs
// user-service WITHOUT Kafka, and the user.verified event is a side effect of
// verification, not part of verifying. So: unset or blank -> register a no-op
// publisher (Null Object pattern - a do-nothing stand-in that implements the
// same interface so callers never need an "if (kafkaEnabled)" branch; analogy:
// a mailbox that politely swallows letters when no postman is configured).
// Set -> exactly the previous behaviour. Local dev is unchanged because
// docker-compose.yml always supplies KAFKA_BOOTSTRAP.
var kafkaBootstrapServers = builder.Configuration["KAFKA_BOOTSTRAP"];

if (string.IsNullOrWhiteSpace(kafkaBootstrapServers))
{
    builder.Services.AddSingleton<IUserVerifiedEventPublisher, NoOpUserVerifiedEventPublisher>();
}
else
{
    // Singleton (via DI container, classic pattern from CLAUDE.md's pattern
    // table): Confluent.Kafka's IProducer<> is explicitly designed to be built
    // ONCE and reused for the lifetime of the process - it owns a connection
    // pool and internal batching buffer that a new instance per request/publish
    // would defeat entirely, the same "one shared instance" reasoning as
    // JwtIssuer's RSA keypair above. The DI container disposes this instance
    // (and flushes any buffered messages) at shutdown.
    builder.Services.AddSingleton<IProducer<string, string>>(_ =>
        new ProducerBuilder<string, string>(new ProducerConfig { BootstrapServers = kafkaBootstrapServers }).Build());

    // Dependency Inversion (SOLID D): OtpService asks the DI container for
    // IUserVerifiedEventPublisher, never for Confluent.Kafka's IProducer<>
    // directly - see that interface's own comment for why. Singleton to match
    // the one-producer-per-process IProducer<> it wraps.
    builder.Services.AddSingleton<IUserVerifiedEventPublisher, KafkaUserVerifiedEventPublisher>();
}

var app = builder.Build();

// Registered as early as possible in the pipeline so it wraps every
// downstream middleware/controller action — see the AddExceptionHandler
// registration above for why this exists. No options object here: passing
// one (e.g. UseExceptionHandler(new ExceptionHandlerOptions { ... })) is what
// wires in the framework's ProblemDetails fallback path — the whole point of
// GlobalExceptionHandler is that it is the one and only thing that runs.
app.UseExceptionHandler();
app.UseStatusCodePages();

// T018: serves whatever ProfilePhotoStorageService writes under wwwroot
// (StoragePath "wwwroot/uploads/photos") back out over HTTP at the
// un-prefixed request path "/uploads/photos" - the no-argument overload maps
// a physical folder to a URL path of the same name automatically. This is
// DELIBERATELY un-prefixed even though ProfilePhotoOptions.BaseUrl (the
// PUBLIC photo_url returned to clients) is "/user/uploads/photos" - every
// route in this service is internally un-prefixed the same way (see
// AuthController's "/auth/google"), because api-gateway's YARP "user-route"
// strips the "/user" segment (PathRemovePrefix) before a request ever
// reaches this container. If StoragePath is ever reconfigured to a
// different physical folder, this call needs a custom
// StaticFileOptions/PhysicalFileProvider to keep pointing at it - only
// BaseUrl's "/user" prefix is exempt from needing to match, by design.
app.UseStaticFiles();

// MapControllers() wires up attribute-routed controllers (AuthController's
// [HttpPost("/auth/google")] etc.) - Program.cs stays a list of
// pipeline/DI registrations, not a place individual routes get mapped inline,
// same intent as the Minimal API version's app.MapAuthEndpoints() before it.
app.MapControllers();

// Health Endpoint as a Dependency Gate: liveness only, same shape as the API
// Gateway's /health from T014. Docker Compose's healthcheck for this service
// polls this route, and every later service that depends_on user-service
// with condition: service_healthy relies on this being a real "the process is
// up" signal. Deliberately no DB ping here — checking downstream
// dependencies is a different concern (readiness, not liveness) and is out
// of scope for this ticket.
app.MapGet("/health", () => Results.Ok());

app.Run();
