namespace user_service.Events;

using user_service.Models;

// Null Object pattern + Liskov Substitution (SOLID L).
//
// Plain English first: a Null Object is a stand-in that implements the same
// interface as the real thing but deliberately does nothing, so the code that
// uses it never needs an "is this feature switched on?" check. Analogy: an
// outgoing-mail tray at a desk where no postman is scheduled to call - people
// still drop letters in, nobody is surprised, and nothing breaks.
//
// Why it is needed here: the deployed slice (T116/T119, Plan B) runs
// user-service without a Kafka broker. Without this class the options were to
// crash at startup (the previous behaviour when KAFKA_BOOTSTRAP was unset) or
// to scatter "if (kafka) ..." checks through OtpService/UserProfileService.
// Registering this implementation instead (Program.cs, only when KAFKA_BOOTSTRAP
// is unset or blank) keeps the callers untouched, because it honours the same
// contract as KafkaUserVerifiedEventPublisher: PublishUserVerified returns
// immediately and never throws.
//
// Consequence to be aware of: with no broker the user.verified event is dropped,
// so Discovery Service never learns the user is verified. That is acceptable only
// because the slice has no Discovery Service; the log line below makes the drop
// visible rather than silent.
public class NoOpUserVerifiedEventPublisher : IUserVerifiedEventPublisher
{
    private readonly ILogger<NoOpUserVerifiedEventPublisher> _logger;

    public NoOpUserVerifiedEventPublisher(ILogger<NoOpUserVerifiedEventPublisher> logger)
    {
        _logger = logger;
        // One line at first resolution (singleton) so an operator who forgot to
        // set KAFKA_BOOTSTRAP finds out from the logs, not from missing data.
        _logger.LogWarning(
            "KAFKA_BOOTSTRAP is not set: user.verified events will be dropped (no-op publisher active).");
    }

    public void PublishUserVerified(User user, DateTime verifiedAt)
    {
        _logger.LogInformation(
            "Dropped {Event} for user {UserId}: no Kafka broker configured.",
            nameof(UserVerifiedEvent),
            user.Id);
    }
}
