using System.Net;
using Microsoft.AspNetCore.Builder;
using HttpOverridesIPNetwork = Microsoft.AspNetCore.HttpOverrides.IPNetwork;

namespace api_gateway.Configuration;

// Twelve-factor config + Dependency Inversion (D in SOLID), same shape as
// JwtOptions/CorsOptions: the list of machines the gateway is willing to
// believe about "who the real visitor is" is bound from the "ForwardedHeaders"
// section, so a deployment can change it with an environment variable
// (ForwardedHeaders__KnownNetworks__0=...) and no rebuild. Named
// TrustedProxyOptions, not ForwardedHeadersOptions, to avoid colliding with
// the framework's own Microsoft.AspNetCore.Builder.ForwardedHeadersOptions
// that this class feeds.
public class TrustedProxyOptions
{
    public const string SectionName = "ForwardedHeaders";

    // CIDR ranges (e.g. "172.16.0.0/12"). The real default lives in
    // appsettings.json, not here: an empty C# default means "forgot to
    // configure" fails safe (only the framework's loopback default stays
    // trusted) instead of silently trusting a literal baked into the binary.
    public string[] KnownNetworks { get; set; } = [];

    // Individual proxy addresses (e.g. "10.0.0.5"), for a proxy whose address
    // is fixed and known rather than somewhere in a whole range.
    public string[] KnownProxies { get; set; } = [];

    // Applies this config onto the framework options. Guard clauses + fail
    // fast: a typo in a trusted-network entry must stop the gateway at
    // startup with a clear message, never be skipped silently - a skipped
    // entry would quietly make the gateway distrust (or mis-trust) its proxy.
    public void ApplyTo(ForwardedHeadersOptions target)
    {
        foreach (var entry in KnownNetworks)
        {
            if (!IPNetwork.TryParse(entry, out var network))
                throw new InvalidOperationException(
                    $"{SectionName}:KnownNetworks contains '{entry}', which is not a valid CIDR range (expected e.g. '172.16.0.0/12').");

            // Trust boundary: a /0 range is "every address on the internet",
            // which defeats the whole point of an allow-list. Refuse it loudly
            // rather than let a misconfiguration re-open the spoofable
            // X-Forwarded-For hole this middleware exists to close.
            if (network.PrefixLength == 0)
                throw new InvalidOperationException(
                    $"{SectionName}:KnownNetworks entry '{entry}' would trust every sender; refusing to start.");

            // ADD to the framework's lists (which already hold loopback) -
            // never Clear() them: clearing would not narrow trust, it would
            // change what the framework considers known.
            target.KnownNetworks.Add(new HttpOverridesIPNetwork(network.BaseAddress, network.PrefixLength));
        }

        foreach (var entry in KnownProxies)
        {
            if (!IPAddress.TryParse(entry, out var address))
                throw new InvalidOperationException(
                    $"{SectionName}:KnownProxies contains '{entry}', which is not a valid IP address.");

            target.KnownProxies.Add(address);
        }
    }
}
