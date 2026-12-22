using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace SnapBridge;

/// <summary>Identity of a sender phone, taken from the X-SnapBridge headers.</summary>
public sealed class SenderInfo
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";

    [JsonIgnore]
    public bool IsValid => !string.IsNullOrWhiteSpace(Id);

    [JsonIgnore]
    public string DisplayName
    {
        get
        {
            var trimmed = (Name ?? "").Trim();
            return trimmed.Length == 0 ? "Phone" : trimmed;
        }
    }
}

/// <summary>One photo that arrived over HTTP.</summary>
public sealed class ReceivedPhoto
{
    public string Path { get; init; } = "";
    public SenderInfo Sender { get; init; } = new();
    public DateTimeOffset ReceivedAt { get; init; }
}

/// <summary>
/// Pairing code, paired tokens, known senders and photo files. The state is
/// saved in %LOCALAPPDATA%\SnapBridge\state.json and survives restarts.
/// </summary>
public sealed class AppState
{
    private sealed class Persisted
    {
        public string DeviceId { get; set; } = "";
        public string PairingCode { get; set; } = "";
        public List<string> Tokens { get; set; } = new();
        public List<SenderInfo> KnownSenders { get; set; } = new();
        public string? SelectedSenderId { get; set; }
    }

    private const int MaxTokens = 32;
    private const int MaxKnownSenders = 12;

    private readonly object _gate = new();
    private readonly string _dataDir;
    private Persisted _data;

    public string DataDirectory => _dataDir;
    public string RecentDirectory => Path.Combine(_dataDir, "recent");
    public string LatestPath => Path.Combine(_dataDir, "latest.jpg");
    private string StatePath => Path.Combine(_dataDir, "state.json");

    public AppState(string? dataDirectory = null)
    {
        _dataDir = dataDirectory ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "SnapBridge");
        Directory.CreateDirectory(_dataDir);
        Directory.CreateDirectory(RecentDirectory);
        _data = Load();
        lock (_gate)
        {
            if (string.IsNullOrWhiteSpace(_data.DeviceId) || _data.DeviceId.Length != 12)
            {
                _data.DeviceId = NewHex(6);
            }
            if (string.IsNullOrEmpty(_data.PairingCode) || _data.PairingCode.Length != 6)
            {
                _data.PairingCode = NewPairingCodeValue();
            }
            if (_data.Tokens == null) _data.Tokens = new();
            if (_data.KnownSenders == null) _data.KnownSenders = new();
            SaveLocked();
        }
    }

    private Persisted Load()
    {
        try
        {
            if (File.Exists(StatePath))
            {
                var loaded = JsonSerializer.Deserialize<Persisted>(File.ReadAllText(StatePath));
                if (loaded != null) return loaded;
            }
        }
        catch
        {
            // A broken state file must not stop the receiver.
        }
        return new Persisted();
    }

    private void SaveLocked()
    {
        try
        {
            var json = JsonSerializer.Serialize(_data, new JsonSerializerOptions { WriteIndented = true });
            var temp = StatePath + ".tmp";
            File.WriteAllText(temp, json);
            File.Move(temp, StatePath, overwrite: true);
        }
        catch
        {
            // Keep running with the state in memory.
        }
    }

    private static string NewHex(int byteCount)
    {
        var bytes = RandomNumberGenerator.GetBytes(byteCount);
        return Convert.ToHexString(bytes).ToLowerInvariant();
    }

    private static string NewPairingCodeValue()
    {
        return RandomNumberGenerator.GetInt32(0, 1_000_000).ToString("D6");
    }

    // MARK: - Identity and pairing

    public string DeviceId
    {
        get { lock (_gate) return _data.DeviceId; }
    }

    public string PairingCode
    {
        get { lock (_gate) return _data.PairingCode; }
    }

    /// <summary>Makes a new 6-digit code. Senders that are already paired keep working.</summary>
    public string NewPairingCode()
    {
        lock (_gate)
        {
            _data.PairingCode = NewPairingCodeValue();
            SaveLocked();
            return _data.PairingCode;
        }
    }

    /// <summary>Returns a new token when the code matches, or null for a wrong code.</summary>
    public string? Pair(string candidate)
    {
        lock (_gate)
        {
            if ((candidate ?? "").Trim() != _data.PairingCode) return null;
            var token = NewHex(16);
            _data.Tokens.Add(token);
            if (_data.Tokens.Count > MaxTokens)
            {
                _data.Tokens.RemoveRange(0, _data.Tokens.Count - MaxTokens);
            }
            SaveLocked();
            return token;
        }
    }

    public bool IsPaired(string token)
    {
        if (string.IsNullOrEmpty(token)) return false;
        lock (_gate) return _data.Tokens.Contains(token);
    }

    // MARK: - Senders

    public List<SenderInfo> KnownSenders
    {
        get { lock (_gate) return _data.KnownSenders.Select(Clone).ToList(); }
    }

    public string? SelectedSenderId
    {
        get { lock (_gate) return _data.SelectedSenderId; }
    }

    public string? SelectedSenderName
    {
        get
        {
            lock (_gate)
            {
                var id = _data.SelectedSenderId;
                if (string.IsNullOrEmpty(id)) return null;
                return _data.KnownSenders.FirstOrDefault(s => s.Id == id)?.DisplayName;
            }
        }
    }

    /// <summary>Remembers a sender and moves it to the front of the list.</summary>
    public void RememberSender(SenderInfo sender, bool selectIfNone)
    {
        if (!sender.IsValid) return;
        lock (_gate)
        {
            _data.KnownSenders.RemoveAll(s => s.Id == sender.Id);
            _data.KnownSenders.Insert(0, new SenderInfo { Id = sender.Id.Trim(), Name = sender.DisplayName });
            if (_data.KnownSenders.Count > MaxKnownSenders)
            {
                _data.KnownSenders.RemoveRange(MaxKnownSenders, _data.KnownSenders.Count - MaxKnownSenders);
            }
            if (selectIfNone && string.IsNullOrEmpty(_data.SelectedSenderId))
            {
                _data.SelectedSenderId = sender.Id.Trim();
            }
            SaveLocked();
        }
    }

    /// <summary>Selects a sender. The phone also sends /select so both sides agree.</summary>
    public void SelectSender(SenderInfo sender)
    {
        if (!sender.IsValid) return;
        lock (_gate)
        {
            RememberSenderLocked(sender);
            _data.SelectedSenderId = sender.Id.Trim();
            SaveLocked();
        }
    }

    public void SelectSenderById(string? id)
    {
        lock (_gate)
        {
            _data.SelectedSenderId = string.IsNullOrWhiteSpace(id) ? null : id.Trim();
            SaveLocked();
        }
    }

    private void RememberSenderLocked(SenderInfo sender)
    {
        _data.KnownSenders.RemoveAll(s => s.Id == sender.Id.Trim());
        _data.KnownSenders.Insert(0, new SenderInfo { Id = sender.Id.Trim(), Name = sender.DisplayName });
        if (_data.KnownSenders.Count > MaxKnownSenders)
        {
            _data.KnownSenders.RemoveRange(MaxKnownSenders, _data.KnownSenders.Count - MaxKnownSenders);
        }
    }

    private static SenderInfo Clone(SenderInfo sender) => new() { Id = sender.Id, Name = sender.Name };

    // MARK: - Photos

    /// <summary>Writes the photo to its own recent file and to latest.jpg.</summary>
    public string SaveJpeg(byte[] jpeg)
    {
        Directory.CreateDirectory(RecentDirectory);
        var stamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var recent = Path.Combine(RecentDirectory, $"snap_{stamp}_{NewHex(3)}.jpg");
        File.WriteAllBytes(recent, jpeg);
        var temp = LatestPath + ".tmp";
        File.WriteAllBytes(temp, jpeg);
        File.Move(temp, LatestPath, overwrite: true);
        return recent;
    }

    /// <summary>Removes photos from earlier runs. The window only shows new ones.</summary>
    public void ClearRecent()
    {
        try
        {
            if (!Directory.Exists(RecentDirectory)) return;
            foreach (var file in Directory.GetFiles(RecentDirectory, "*.jpg"))
            {
                try { File.Delete(file); } catch { }
            }
        }
        catch
        {
        }
    }
}
