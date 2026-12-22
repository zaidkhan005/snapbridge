using System.Net.Http;
using System.Reflection;
using System.Text.Json;

namespace SnapBridge;

public sealed class UpdateInfo
{
    public string Version { get; set; } = "";
    public string BuildId { get; set; } = "";
    public long Size { get; set; }
    public string Sha256 { get; set; } = "";
    public List<string> Notes { get; set; } = new();
}

/// <summary>
/// Checks the win-latest release on GitHub for a newer version name. Windows
/// cannot replace a running program by itself, so the window shows a button
/// that opens the download page.
/// </summary>
public sealed class UpdateChecker : IDisposable
{
    public const string ReleasePageUrl = "https://github.com/zaidkhan005/snapbridge/releases/tag/win-latest";
    private const string ReleaseInfoUrl =
        "https://github.com/zaidkhan005/snapbridge/releases/download/win-latest/release.json";
    private static readonly TimeSpan CheckInterval = TimeSpan.FromMinutes(2);

    private readonly HttpClient _client = new() { Timeout = TimeSpan.FromSeconds(15) };
    private CancellationTokenSource? _cts;

    /// <summary>Raised on a worker thread when GitHub has a newer version.</summary>
    public event Action<UpdateInfo>? UpdateAvailable;

    public static string LocalVersion
    {
        get
        {
            var text = typeof(UpdateChecker).Assembly
                .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "1.0.0";
            var plus = text.IndexOf('+');
            return (plus >= 0 ? text.Substring(0, plus) : text).Trim();
        }
    }

    public void Start()
    {
        if (_cts != null) return;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        _ = Task.Run(() => LoopAsync(token));
    }

    public void Dispose()
    {
        try { _cts?.Cancel(); } catch { }
        try { _cts?.Dispose(); } catch { }
        _cts = null;
        try { _client.Dispose(); } catch { }
    }

    private async Task LoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                await CheckOnceAsync(token).ConfigureAwait(false);
            }
            catch
            {
                // No internet is fine. The receiver keeps working.
            }
            try
            {
                await Task.Delay(CheckInterval, token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private async Task CheckOnceAsync(CancellationToken token)
    {
        var stamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        using var request = new HttpRequestMessage(HttpMethod.Get, $"{ReleaseInfoUrl}?ts={stamp}");
        request.Headers.TryAddWithoutValidation("Cache-Control", "no-cache");
        using var response = await _client.SendAsync(request, token).ConfigureAwait(false);
        if (!response.IsSuccessStatusCode) return;
        var body = await response.Content.ReadAsStringAsync(token).ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(body)) return;

        UpdateInfo? info;
        try
        {
            info = JsonSerializer.Deserialize<UpdateInfo>(body);
        }
        catch
        {
            return;
        }
        if (info == null || string.IsNullOrWhiteSpace(info.Version)) return;
        if (CompareVersions(info.Version, LocalVersion) > 0)
        {
            UpdateAvailable?.Invoke(info);
        }
    }

    /// <summary>Compares dotted version names such as "1.4" and "1.10".</summary>
    public static int CompareVersions(string a, string b)
    {
        static List<int> Parts(string text)
        {
            var parts = new List<int>();
            foreach (var item in text.Trim().Split('.', '-'))
            {
                if (int.TryParse(item.Trim(), out var number)) parts.Add(number);
            }
            return parts;
        }

        var left = Parts(a);
        var right = Parts(b);
        var count = Math.Max(left.Count, right.Count);
        for (var i = 0; i < count; i++)
        {
            var l = i < left.Count ? left[i] : 0;
            var r = i < right.Count ? right[i] : 0;
            if (l != r) return l > r ? 1 : -1;
        }
        return 0;
    }
}
