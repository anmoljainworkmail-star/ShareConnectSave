using System.ComponentModel.DataAnnotations;

namespace user_service.Configuration;

// Retry with backoff (transient fault handling) + No Hardcoded Config.
//
// Plain English first: picture a shop that locks up and switches its lights
// off whenever it is empty. The first customer after closing has to wait while
// someone unlocks and powers everything on. The Azure SQL free database behaves
// exactly like that - after a quiet spell it pauses, and the first connection
// can take 30-60 seconds to be answered. An impatient client (EF Core's default:
// no retry, 30 s command timeout) gives up and the service crashes or returns
// errors to the first users. These three numbers tell EF Core how patient to be:
// how many times to knock again, how long to wait between knocks at most, and
// how long a single command may run before it is abandoned.
//
// Same typed-options shape as OtpOptions/JwtIssuerOptions (Dependency Inversion,
// SOLID D): Program.cs reads IOptions<DatabaseResilienceOptions>, never a
// literal. Defaults live here and in appsettings.json's "Database" section so
// local dev needs zero config; the cloud overrides them through the standard
// double-underscore env vars (Database__CommandTimeoutSeconds, ...) with no
// rebuild - the twelve-factor point: one image, different behaviour per
// environment.
//
// Fail Fast: the [Range] attributes are enforced at startup (see Program.cs,
// ValidateDataAnnotations + ValidateOnStart). A typo such as a 5-second command
// timeout must stop the boot with a clear message, not silently reintroduce the
// "first request after a pause fails" bug this ticket exists to remove.
public class DatabaseResilienceOptions
{
    public const string SectionName = "Database";

    // Transient fault = a failure that is expected to go away by itself (the
    // database is waking up, a brief network blip). A permanent fault (bad
    // password, missing table) is never retried by EF's SQL Server strategy, so
    // a high count here cannot mask a real bug. 5 retries with exponential
    // backoff capped by MaxRetryDelaySeconds comfortably spans a ~60 s resume.
    [Range(0, 20)]
    public int MaxRetryCount { get; set; } = 5;

    // Upper bound on the wait between two retries. EF doubles the delay each
    // attempt (with jitter) until it reaches this cap, so waits grow instead
    // of hammering a database that is still starting.
    [Range(1, 300)]
    public int MaxRetryDelaySeconds { get; set; } = 30;

    // How long ONE command may run, which is also how long the very first
    // query after a pause is allowed to wait while the database resumes. The
    // ticket sets 60 s as the floor, so the validator refuses anything lower.
    [Range(60, 600)]
    public int CommandTimeoutSeconds { get; set; } = 60;
}
