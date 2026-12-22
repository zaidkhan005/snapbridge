using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace SnapBridge;

/// <summary>
/// TCP/HTTP server on port 8765. It speaks the same protocol as the Mac
/// receiver, so SnapBridge Shutter (Android) and SnapBridge Receiver (iOS)
/// can pair, select and upload without changes.
/// </summary>
public sealed class SnapBridgeHttpServer : IDisposable
{
    public const int DefaultPort = 8765;
    public const int MaxUploadBytes = 25 * 1024 * 1024;
    private const int MaxHeaderBytes = 64 * 1024;

    private enum Route { Upload, Select, Pair }

    private sealed class ParsedRequest
    {
        public Route Route;
        public int ContentLength;
        public bool ExpectContinue;
        public string DeviceId = "";
        public string DeviceName = "";
        public string Token = "";
        public string PairCode = "";
    }

    private readonly AppState _state;
    private readonly int _port;
    private readonly object _gate = new();
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _loop;
    private bool _running;
    private string? _lastError;

    /// <summary>Raised on a worker thread after a photo is saved.</summary>
    public event Action<ReceivedPhoto>? PhotoReceived;

    /// <summary>Raised on a worker thread after a sender pairs or selects this PC.</summary>
    public event Action? SendersChanged;

    public int Port => _port;

    public bool IsRunning
    {
        get { lock (_gate) return _running; }
    }

    public string? LastError
    {
        get { lock (_gate) return _lastError; }
    }

    public SnapBridgeHttpServer(AppState state, int port = DefaultPort)
    {
        _state = state;
        _port = port;
    }

    public void Start()
    {
        lock (_gate)
        {
            if (_cts != null) return;
            _cts = new CancellationTokenSource();
            var token = _cts.Token;
            _loop = Task.Run(() => AcceptLoopAsync(token));
        }
    }

    public void Stop()
    {
        CancellationTokenSource? cts;
        TcpListener? listener;
        Task? loop;
        lock (_gate)
        {
            cts = _cts;
            listener = _listener;
            loop = _loop;
            _cts = null;
            _listener = null;
            _loop = null;
            _running = false;
        }
        try { cts?.Cancel(); } catch { }
        try { listener?.Stop(); } catch { }
        if (loop != null)
        {
            try { loop.Wait(1500); } catch { }
        }
        try { cts?.Dispose(); } catch { }
    }

    public void Dispose() => Stop();

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            TcpListener? listener = null;
            try
            {
                listener = new TcpListener(IPAddress.Any, _port);
                listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                listener.Start();
                lock (_gate)
                {
                    _listener = listener;
                    _running = true;
                    _lastError = null;
                }

                while (!token.IsCancellationRequested)
                {
                    TcpClient client;
                    try
                    {
                        client = await listener.AcceptTcpClientAsync(token).ConfigureAwait(false);
                    }
                    catch (OperationCanceledException)
                    {
                        break;
                    }
                    catch (Exception)
                    {
                        if (token.IsCancellationRequested) break;
                        await Task.Delay(100, token).ConfigureAwait(false);
                        continue;
                    }
                    _ = Task.Run(() => HandleClient(client));
                }
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception ex)
            {
                lock (_gate)
                {
                    _lastError = ex.Message;
                    _running = false;
                }
            }
            finally
            {
                try { listener?.Stop(); } catch { }
                lock (_gate)
                {
                    if (_listener == listener) _listener = null;
                    _running = false;
                }
            }

            if (!token.IsCancellationRequested)
            {
                try { await Task.Delay(3000, token).ConfigureAwait(false); }
                catch (OperationCanceledException) { break; }
            }
        }
    }

    private void HandleClient(TcpClient client)
    {
        using (client)
        {
            try
            {
                client.NoDelay = true;
                client.ReceiveTimeout = 15000;
                client.SendTimeout = 15000;
                using var stream = client.GetStream();

                // Read the header block.
                var acc = new MemoryStream();
                var chunk = new byte[16 * 1024];
                int headerEnd = -1;
                while (headerEnd < 0)
                {
                    var count = stream.Read(chunk, 0, chunk.Length);
                    if (count <= 0) return;
                    acc.Write(chunk, 0, count);
                    headerEnd = FindHeaderEnd(acc.GetBuffer(), (int)acc.Length);
                    if (headerEnd < 0 && acc.Length > MaxHeaderBytes)
                    {
                        SendResponse(stream, "431 Request Header Fields Too Large");
                        return;
                    }
                }

                var all = acc.ToArray();
                var headerText = Encoding.UTF8.GetString(all, 0, headerEnd);
                var parsed = ParseHeaders(headerText, stream);
                if (parsed == null) return;

                var bodyStart = headerEnd + 4;
                var body = new byte[parsed.ContentLength];
                var buffered = Math.Min(all.Length - bodyStart, parsed.ContentLength);
                if (buffered > 0)
                {
                    Buffer.BlockCopy(all, bodyStart, body, 0, buffered);
                }

                if (buffered < parsed.ContentLength && parsed.ExpectContinue)
                {
                    var continueBytes = Encoding.ASCII.GetBytes("HTTP/1.1 100 Continue\r\n\r\n");
                    stream.Write(continueBytes, 0, continueBytes.Length);
                    stream.Flush();
                }

                var have = buffered;
                while (have < parsed.ContentLength)
                {
                    var count = stream.Read(body, have, parsed.ContentLength - have);
                    if (count <= 0) return;
                    have += count;
                }

                switch (parsed.Route)
                {
                    case Route.Pair:
                        if (!IsValidSender(parsed))
                        {
                            SendText(stream, "401 Unauthorized", "Wrong pairing code");
                            return;
                        }
                        var newToken = _state.Pair(parsed.PairCode);
                        if (newToken != null)
                        {
                            SendText(stream, "200 OK", newToken);
                        }
                        else
                        {
                            SendText(stream, "401 Unauthorized", "Wrong pairing code");
                        }
                        return;

                    case Route.Select:
                        if (!_state.IsPaired(parsed.Token))
                        {
                            SendText(stream, "401 Unauthorized", "Pairing needed");
                            return;
                        }
                        var sender = SenderFrom(parsed);
                        if (!sender.IsValid)
                        {
                            SendText(stream, "400 Bad Request", "Missing device id");
                            return;
                        }
                        _state.SelectSender(sender);
                        SendText(stream, "200 OK", "OK");
                        RaiseSendersChanged();
                        return;

                    case Route.Upload:
                        if (!_state.IsPaired(parsed.Token))
                        {
                            SendText(stream, "401 Unauthorized", "Pairing needed");
                            return;
                        }
                        if (!IsJpeg(body))
                        {
                            SendText(stream, "400 Bad Request", "Invalid JPEG");
                            return;
                        }
                        string path;
                        try
                        {
                            path = _state.SaveJpeg(body);
                        }
                        catch
                        {
                            SendText(stream, "400 Bad Request", "Invalid JPEG");
                            return;
                        }
                        var uploadSender = SenderFrom(parsed);
                        _state.RememberSender(uploadSender, selectIfNone: true);
                        SendText(stream, "200 OK", "OK");
                        RaisePhotoReceived(new ReceivedPhoto
                        {
                            Path = path,
                            Sender = uploadSender,
                            ReceivedAt = DateTimeOffset.Now,
                        });
                        return;
                }
            }
            catch
            {
                // A broken connection must not stop the server.
            }
        }
    }

    private void RaisePhotoReceived(ReceivedPhoto photo)
    {
        try { PhotoReceived?.Invoke(photo); } catch { }
    }

    private void RaiseSendersChanged()
    {
        try { SendersChanged?.Invoke(); } catch { }
    }

    private static SenderInfo SenderFrom(ParsedRequest request)
    {
        return new SenderInfo { Id = request.DeviceId, Name = request.DeviceName };
    }

    private static bool IsValidSender(ParsedRequest request)
    {
        return !string.IsNullOrWhiteSpace(request.DeviceId);
    }

    /// <summary>A JPEG starts with FF D8 FF. Same check as the Mac receiver.</summary>
    public static bool IsJpeg(byte[] data)
    {
        return data.Length >= 3 && data[0] == 0xFF && data[1] == 0xD8 && data[2] == 0xFF;
    }

    private static int FindHeaderEnd(byte[] data, int length)
    {
        for (var i = 0; i + 3 < length; i++)
        {
            if (data[i] == 13 && data[i + 1] == 10 && data[i + 2] == 13 && data[i + 3] == 10)
            {
                return i;
            }
        }
        return -1;
    }

    /// <summary>
    /// Returns the request, or null after sending an error response. The
    /// checks and status codes match mac-receiver/Sources/HTTPServer.swift.
    /// </summary>
    private static ParsedRequest? ParseHeaders(string text, NetworkStream stream)
    {
        var lines = text.Split("\r\n");
        if (lines.Length == 0)
        {
            SendText(stream, "400 Bad Request", "");
            return null;
        }

        var parts = lines[0].Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length < 2)
        {
            SendText(stream, "400 Bad Request", "");
            return null;
        }

        var method = parts[0];
        var target = parts[1];
        var queryIndex = target.IndexOf('?');
        var path = queryIndex >= 0 ? target.Substring(0, queryIndex) : target;

        if (method != "POST")
        {
            SendResponse(stream, "405 Method Not Allowed", extraHeaders: new Dictionary<string, string> { ["Allow"] = "POST" });
            return null;
        }

        var headers = new Dictionary<string, string>(StringComparer.Ordinal);
        for (var i = 1; i < lines.Length; i++)
        {
            var colon = lines[i].IndexOf(':');
            if (colon < 0) continue;
            var name = lines[i].Substring(0, colon).Trim().ToLowerInvariant();
            var value = lines[i].Substring(colon + 1).Trim();
            headers[name] = value;
        }

        var request = new ParsedRequest();
        switch (path)
        {
            case "/upload":
                request.Route = Route.Upload;
                break;
            case "/select":
                request.Route = Route.Select;
                break;
            case "/pair":
                request.Route = Route.Pair;
                break;
            default:
                SendText(stream, "404 Not Found", "");
                return null;
        }

        if (!headers.TryGetValue("content-length", out var lengthText) ||
            !int.TryParse(lengthText, NumberStyles.None, CultureInfo.InvariantCulture, out var length) ||
            length < 0)
        {
            SendText(stream, "411 Length Required", "Content-Length is required");
            return null;
        }
        if (length > MaxUploadBytes)
        {
            SendText(stream, "413 Payload Too Large", "Image is too large");
            return null;
        }
        if (request.Route == Route.Upload &&
            headers.TryGetValue("content-type", out var contentType) &&
            !contentType.StartsWith("image/jpeg", StringComparison.OrdinalIgnoreCase))
        {
            SendText(stream, "415 Unsupported Media Type", "Use image/jpeg");
            return null;
        }

        headers.TryGetValue("x-snapbridge-device-name", out var rawName);
        headers.TryGetValue("x-snapbridge-device-id", out var rawId);
        headers.TryGetValue("x-snapbridge-token", out var rawToken);
        headers.TryGetValue("x-snapbridge-pair-code", out var rawCode);

        request.DeviceId = (rawId ?? "").Trim();
        request.DeviceName = DecodeHeaderName(rawName ?? "");
        request.Token = (rawToken ?? "").Trim();
        request.PairCode = (rawCode ?? "").Trim();
        request.ContentLength = length;
        request.ExpectContinue = headers.TryGetValue("expect", out var expect) &&
                                 expect.Equals("100-continue", StringComparison.OrdinalIgnoreCase);
        return request;
    }

    /// <summary>
    /// Senders use URL encoding for the device name. Android's URLEncoder
    /// writes a space as '+', so '+' is turned back into a space first.
    /// </summary>
    public static string DecodeHeaderName(string raw)
    {
        try
        {
            var text = raw.Replace('+', ' ');
            return Uri.UnescapeDataString(text).Trim();
        }
        catch
        {
            return raw.Trim();
        }
    }

    private static void SendText(NetworkStream stream, string status, string body)
    {
        SendResponse(stream, status, body.Length > 0 ? "text/plain" : null, body);
    }

    private static void SendResponse(
        NetworkStream stream,
        string status,
        string? contentType = null,
        string? body = null,
        Dictionary<string, string>? extraHeaders = null)
    {
        var bodyBytes = Encoding.UTF8.GetBytes(body ?? "");
        var headers = new Dictionary<string, string>(StringComparer.Ordinal);
        if (extraHeaders != null)
        {
            foreach (var pair in extraHeaders) headers[pair.Key] = pair.Value;
        }
        headers["Content-Length"] = bodyBytes.Length.ToString(CultureInfo.InvariantCulture);
        headers["Connection"] = "close";
        headers["Cache-Control"] = "no-store";
        if (contentType != null)
        {
            headers["Content-Type"] = contentType;
        }

        var head = new StringBuilder();
        head.Append("HTTP/1.1 ").Append(status).Append("\r\n");
        foreach (var key in headers.Keys.OrderBy(k => k, StringComparer.Ordinal))
        {
            head.Append(key).Append(": ").Append(headers[key]).Append("\r\n");
        }
        head.Append("\r\n");

        var headBytes = Encoding.UTF8.GetBytes(head.ToString());
        stream.Write(headBytes, 0, headBytes.Length);
        if (bodyBytes.Length > 0)
        {
            stream.Write(bodyBytes, 0, bodyBytes.Length);
        }
        stream.Flush();
    }
}
