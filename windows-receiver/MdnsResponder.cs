using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

namespace SnapBridge;

/// <summary>
/// Small Multicast DNS responder. It advertises `_snapbridge._tcp` on port
/// 8765 with the same TXT record as the Mac receiver (`app`, `id`, `name`),
/// so Mac, iOS and Android senders find this PC without an IP address.
/// Replies go to the querier's address and port; announcements go to the
/// mDNS multicast group.
/// </summary>
public sealed class MdnsResponder : IDisposable
{
    private static readonly IPAddress GroupAddress = IPAddress.Parse("224.0.0.251");
    private const int MdnsPort = 5353;
    private const uint RecordTtl = 120;

    private sealed record DnsRecord(string[] Name, ushort Type, bool CacheFlush, byte[] Rdata);
    private sealed record DnsQuestion(string[] Labels, ushort Type, ushort Class);

    private readonly string _instanceName;
    private readonly string _hostLabel;
    private readonly int _port;
    private readonly List<KeyValuePair<string, string>> _txt;
    private readonly Func<IReadOnlyList<IPAddress>> _addresses;
    private const string ServiceKey = "_snapbridge._tcp.local";
    private const string MetaKey = "_services._dns-sd._udp.local";

    private readonly object _gate = new();
    private UdpClient? _udp;
    private CancellationTokenSource? _cts;
    private Task? _loop;
    private Task? _announce;
    private string? _error;

    public string? LastError
    {
        get { lock (_gate) return _error; }
    }

    public bool IsRunning
    {
        get { lock (_gate) return _cts != null; }
    }

    public MdnsResponder(
        string instanceName,
        string hostLabel,
        int port,
        IEnumerable<KeyValuePair<string, string>> txt,
        Func<IReadOnlyList<IPAddress>>? addresses = null)
    {
        _instanceName = SanitizeInstanceName(instanceName);
        _hostLabel = SanitizeHostLabel(hostLabel);
        _port = port;
        _txt = txt.ToList();
        _addresses = addresses ?? LocalIPv4Addresses;
    }

    // MARK: - Lifecycle

    public bool Start()
    {
        lock (_gate)
        {
            if (_cts != null) return true;
            try
            {
                var udp = new UdpClient(AddressFamily.InterNetwork);
                udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                udp.Client.Bind(new IPEndPoint(IPAddress.Any, MdnsPort));
                try
                {
                    udp.Client.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastLoopback, true);
                }
                catch
                {
                }
                JoinGroups(udp);

                _udp = udp;
                _error = null;
                var cts = new CancellationTokenSource();
                _cts = cts;
                var token = cts.Token;
                _loop = Task.Run(() => ReceiveLoopAsync(udp, token));
                _announce = Task.Run(() => AnnounceLoopAsync(udp, token));
                return true;
            }
            catch (Exception ex)
            {
                _error = ex.Message;
                try { _udp?.Dispose(); } catch { }
                _udp = null;
                try { _cts?.Cancel(); } catch { }
                try { _cts?.Dispose(); } catch { }
                _cts = null;
                return false;
            }
        }
    }

    public void Stop()
    {
        CancellationTokenSource? cts;
        UdpClient? udp;
        Task? loop;
        Task? announce;
        lock (_gate)
        {
            cts = _cts;
            udp = _udp;
            loop = _loop;
            announce = _announce;
            _cts = null;
            _udp = null;
            _loop = null;
            _announce = null;
        }
        try { cts?.Cancel(); } catch { }
        try { udp?.Dispose(); } catch { }
        if (loop != null && Task.CurrentId != loop.Id)
        {
            try { loop.Wait(1000); } catch { }
        }
        if (announce != null && Task.CurrentId != announce.Id)
        {
            try { announce.Wait(1000); } catch { }
        }
        try { cts?.Dispose(); } catch { }
    }

    public void Dispose() => Stop();

    // MARK: - Socket loop

    private static void JoinGroups(UdpClient udp)
    {
        var joined = false;
        foreach (var address in LocalIPv4Addresses())
        {
            try
            {
                udp.JoinMulticastGroup(GroupAddress, address);
                joined = true;
            }
            catch
            {
            }
        }
        if (!joined)
        {
            try { udp.JoinMulticastGroup(GroupAddress); } catch { }
        }
    }

    private async Task ReceiveLoopAsync(UdpClient udp, CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            UdpReceiveResult result;
            try
            {
                result = await udp.ReceiveAsync(token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException)
            {
                if (token.IsCancellationRequested) break;
                try { await Task.Delay(100, token).ConfigureAwait(false); } catch (OperationCanceledException) { break; }
                continue;
            }
            try
            {
                HandleQuery(udp, result.Buffer, result.RemoteEndPoint);
            }
            catch
            {
                // A malformed packet must not stop the responder.
            }
        }
    }

    private async Task AnnounceLoopAsync(UdpClient udp, CancellationToken token)
    {
        try
        {
            SendAnnouncement(udp);
            await Task.Delay(1000, token).ConfigureAwait(false);
            SendAnnouncement(udp);
            while (!token.IsCancellationRequested)
            {
                await Task.Delay(60000, token).ConfigureAwait(false);
                if (token.IsCancellationRequested) break;
                // The network may have changed. Join again and tell the network we are here.
                JoinGroups(udp);
                SendAnnouncement(udp);
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch
        {
        }
    }

    private void SendAnnouncement(UdpClient udp)
    {
        try
        {
            var answers = new List<DnsRecord> { ServicePtr() };
            var additionals = new List<DnsRecord>();
            additionals.Add(SrvRecord());
            additionals.Add(TxtRecord());
            additionals.AddRange(ARecords());
            var message = BuildMessage(0, qd: 0, answers, additionals);
            udp.Send(message, message.Length, new IPEndPoint(GroupAddress, MdnsPort));
        }
        catch
        {
        }
    }

    // MARK: - Query handling

    private void HandleQuery(UdpClient udp, byte[] packet, IPEndPoint remote)
    {
        if (!TryParseQuery(packet, out var id, out var questions)) return;

        var answers = new List<DnsRecord>();
        var additionals = new List<DnsRecord>();
        var seenAnswers = new HashSet<string>();
        var seenAdditionals = new HashSet<string>();

        void AddAnswer(DnsRecord record)
        {
            if (seenAnswers.Add(Key(record))) answers.Add(record);
        }

        void AddAdditional(DnsRecord record)
        {
            var key = Key(record);
            if (seenAnswers.Contains(key)) return;
            if (seenAdditionals.Add(key)) additionals.Add(record);
        }

        foreach (var question in questions)
        {
            var name = string.Join(".", question.Labels).ToLowerInvariant();
            var type = question.Type;
            var qclass = question.Class & 0x7FFF;
            if (qclass != 1 && qclass != 255) continue;

            var wantsAny = type == 255;

            if ((type == 12 || wantsAny) && name == ServiceKey)
            {
                AddAnswer(ServicePtr());
                AddAdditional(SrvRecord());
                AddAdditional(TxtRecord());
                foreach (var record in ARecords()) AddAdditional(record);
            }

            if ((type == 12 || wantsAny) && name == MetaKey)
            {
                AddAnswer(new DnsRecord(ServiceLabels(), 12, false, NameRdata(ServiceLabels())));
            }

            if (name == InstanceKey)
            {
                if (type == 33 || wantsAny)
                {
                    AddAnswer(SrvRecord());
                    foreach (var record in ARecords()) AddAdditional(record);
                }
                if (type == 16 || wantsAny)
                {
                    AddAnswer(TxtRecord());
                }
            }

            if (name == HostKey && (type == 1 || wantsAny))
            {
                foreach (var record in ARecords()) AddAnswer(record);
            }
        }

        if (answers.Count == 0) return;

        // Unicast reply to the querier. Android NSD queries from a temporary
        // port and Apple Bonjour also accepts unicast replies on port 5353.
        var message = BuildMessage(id, qd: 0, answers, additionals);
        udp.Send(message, message.Length, remote);
    }

    private static string Key(DnsRecord record)
    {
        return string.Join(".", record.Name).ToLowerInvariant() + "|" + record.Type;
    }

    // MARK: - Records

    private static string[] ServiceLabels() => new[] { "_snapbridge", "_tcp", "local" };

    private string[] InstanceLabels() => new[] { _instanceName, "_snapbridge", "_tcp", "local" };

    private string[] HostLabels() => new[] { _hostLabel, "local" };

    private string InstanceKey => (_instanceName + "." + ServiceKey).ToLowerInvariant();

    private string HostKey => (_hostLabel + ".local").ToLowerInvariant();

    private DnsRecord ServicePtr()
    {
        return new DnsRecord(ServiceLabels(), 12, false, NameRdata(InstanceLabels()));
    }

    private DnsRecord SrvRecord()
    {
        using var ms = new MemoryStream();
        WriteU16(ms, 0);
        WriteU16(ms, 0);
        WriteU16(ms, _port);
        WriteName(ms, HostLabels());
        return new DnsRecord(InstanceLabels(), 33, true, ms.ToArray());
    }

    private DnsRecord TxtRecord()
    {
        using var ms = new MemoryStream();
        var wrote = false;
        foreach (var pair in _txt)
        {
            var item = Encoding.UTF8.GetBytes(pair.Key + "=" + pair.Value);
            if (item.Length == 0 || item.Length > 255) continue;
            ms.WriteByte((byte)item.Length);
            ms.Write(item, 0, item.Length);
            wrote = true;
        }
        if (!wrote) ms.WriteByte(0);
        return new DnsRecord(InstanceLabels(), 16, true, ms.ToArray());
    }

    private IEnumerable<DnsRecord> ARecords()
    {
        IReadOnlyList<IPAddress> list;
        try
        {
            list = _addresses();
        }
        catch
        {
            yield break;
        }
        var seen = new HashSet<string>();
        foreach (var address in list)
        {
            var bytes = address.GetAddressBytes();
            if (bytes.Length != 4) continue;
            if (!seen.Add(address.ToString())) continue;
            yield return new DnsRecord(HostLabels(), 1, true, bytes);
        }
    }

    // MARK: - Wire format

    private static byte[] BuildMessage(ushort id, int qd, List<DnsRecord> answers, List<DnsRecord> additionals)
    {
        using var ms = new MemoryStream();
        WriteU16(ms, id);
        WriteU16(ms, 0x8400); // response + authoritative answer
        WriteU16(ms, qd);
        WriteU16(ms, answers.Count);
        WriteU16(ms, 0);
        WriteU16(ms, additionals.Count);
        foreach (var record in answers) WriteRecord(ms, record);
        foreach (var record in additionals) WriteRecord(ms, record);
        return ms.ToArray();
    }

    private static void WriteRecord(Stream stream, DnsRecord record)
    {
        WriteName(stream, record.Name);
        WriteU16(stream, record.Type);
        WriteU16(stream, record.CacheFlush ? 0x8001 : 0x0001);
        WriteU32(stream, RecordTtl);
        WriteU16(stream, record.Rdata.Length);
        stream.Write(record.Rdata, 0, record.Rdata.Length);
    }

    private static void WriteU16(Stream stream, int value)
    {
        stream.WriteByte((byte)((value >> 8) & 0xFF));
        stream.WriteByte((byte)(value & 0xFF));
    }

    private static void WriteU32(Stream stream, uint value)
    {
        stream.WriteByte((byte)((value >> 24) & 0xFF));
        stream.WriteByte((byte)((value >> 16) & 0xFF));
        stream.WriteByte((byte)((value >> 8) & 0xFF));
        stream.WriteByte((byte)(value & 0xFF));
    }

    private static void WriteName(Stream stream, IReadOnlyList<string> labels)
    {
        foreach (var label in labels)
        {
            var bytes = Encoding.UTF8.GetBytes(label);
            if (bytes.Length == 0 || bytes.Length > 63) continue;
            stream.WriteByte((byte)bytes.Length);
            stream.Write(bytes, 0, bytes.Length);
        }
        stream.WriteByte(0);
    }

    private static byte[] NameRdata(string[] labels)
    {
        using var ms = new MemoryStream();
        WriteName(ms, labels);
        return ms.ToArray();
    }

    // MARK: - Query parsing

    private static bool TryParseQuery(byte[] packet, out ushort id, out List<DnsQuestion> questions)
    {
        id = 0;
        questions = new List<DnsQuestion>();
        if (packet.Length < 12) return false;

        id = (ushort)((packet[0] << 8) | packet[1]);
        var flags = (ushort)((packet[2] << 8) | packet[3]);
        if ((flags & 0x8000) != 0) return false; // a response, not a query

        var qdCount = (packet[4] << 8) | packet[5];
        if (qdCount <= 0 || qdCount > 32) return false;

        var pos = 12;
        for (var i = 0; i < qdCount; i++)
        {
            if (!TryReadName(packet, ref pos, out var labels)) return false;
            if (pos + 4 > packet.Length) return false;
            var type = (ushort)((packet[pos] << 8) | packet[pos + 1]);
            var cls = (ushort)((packet[pos + 2] << 8) | packet[pos + 3]);
            pos += 4;
            questions.Add(new DnsQuestion(labels, type, cls));
        }
        return true;
    }

    private static bool TryReadName(byte[] packet, ref int pos, out string[] labels)
    {
        var result = new List<string>();
        labels = Array.Empty<string>();
        var p = pos;
        var jumped = false;
        var nextPos = 0;
        var guard = 0;

        while (true)
        {
            if (p >= packet.Length || ++guard > 128) return false;
            var length = packet[p];
            if (length == 0)
            {
                p++;
                break;
            }
            if ((length & 0xC0) == 0xC0)
            {
                if (p + 1 >= packet.Length) return false;
                var offset = ((length & 0x3F) << 8) | packet[p + 1];
                if (!jumped)
                {
                    nextPos = p + 2;
                    jumped = true;
                }
                if (offset >= packet.Length) return false;
                p = offset;
                continue;
            }
            if ((length & 0xC0) != 0) return false;
            p++;
            if (p + length > packet.Length) return false;
            result.Add(Encoding.UTF8.GetString(packet, p, length));
            p += length;
        }

        pos = jumped ? nextPos : p;
        labels = result.ToArray();
        return true;
    }

    // MARK: - Helpers

    /// <summary>IPv4 addresses of active network interfaces, without loopback.</summary>
    public static IReadOnlyList<IPAddress> LocalIPv4Addresses()
    {
        var list = new List<IPAddress>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    if (IPAddress.IsLoopback(ua.Address)) continue;
                    if (!list.Contains(ua.Address)) list.Add(ua.Address);
                }
            }
        }
        catch
        {
        }
        return list;
    }

    private static string SanitizeInstanceName(string name)
    {
        var sb = new StringBuilder();
        foreach (var ch in (name ?? "").Trim())
        {
            sb.Append(ch >= 32 && ch <= 126 && ch != '.' && ch != '\\' ? ch : ' ');
        }
        var text = sb.ToString().Trim();
        while (text.Contains("  ")) text = text.Replace("  ", " ");
        if (text.Length == 0) text = "SnapBridge Windows";
        if (text.Length > 48) text = text.Substring(0, 48).Trim();
        return text;
    }

    private static string SanitizeHostLabel(string label)
    {
        var sb = new StringBuilder();
        foreach (var ch in (label ?? "").ToLowerInvariant())
        {
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '-') sb.Append(ch);
        }
        var text = sb.ToString().Trim('-');
        if (text.Length == 0) text = "snapbridge-pc";
        if (text.Length > 40) text = text.Substring(0, 40).Trim('-');
        return text;
    }
}
