using System.Collections.Specialized;
using System.Diagnostics;
using System.Drawing;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace SnapBridge;

/// <summary>
/// Owns the tray icon, the receiver window and the background services.
/// Closing the window hides it; the receiver keeps running in the tray.
/// </summary>
internal sealed class TrayContext : ApplicationContext
{
    private readonly AppState _state;
    private readonly SnapBridgeHttpServer _server;
    private readonly MdnsResponder _mdns;
    private readonly MainForm _form;
    private readonly NotifyIcon _tray;
    private readonly UpdateChecker _updates;
    private readonly System.Windows.Forms.Timer _statusTimer;
    private bool _exiting;
    private bool _hiddenHintShown;
    private string? _lastUpdateKey;

    public TrayContext()
    {
        _state = new AppState();
        _state.ClearRecent();

        _form = new MainForm(_state);
        _server = new SnapBridgeHttpServer(_state);
        _mdns = new MdnsResponder(
            DeviceName(),
            "snapbridge-" + _state.DeviceId,
            SnapBridgeHttpServer.DefaultPort,
            TxtEntries());

        _tray = new NotifyIcon
        {
            Icon = Theme.CreateCameraIcon(),
            Text = "SnapBridge photo receiver",
            Visible = true,
        };
        var menu = new ContextMenuStrip();
        menu.Items.Add("Open SnapBridge", null, (_, _) => ShowWindow());
        menu.Items.Add("Open Photos Folder", null, (_, _) => OpenFolder());
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Quit", null, (_, _) => ExitApp());
        _tray.ContextMenuStrip = menu;
        _tray.DoubleClick += (_, _) => ShowWindow();
        _tray.BalloonTipClicked += (_, _) => ShowWindow();

        _form.NewCodeRequested += (_, _) =>
        {
            _state.NewPairingCode();
            _form.RefreshAll();
            _form.SetReceiverStatus(_server.IsRunning, _mdns.IsRunning, _server.LastError);
        };
        _form.ClearSenderRequested += (_, _) =>
        {
            _state.SelectSenderById(null);
            _form.RefreshAll();
        };
        _form.SelectSenderRequested += (_, id) =>
        {
            _state.SelectSenderById(id);
            _form.RefreshAll();
        };
        _form.CopyLatestRequested += (_, _) =>
        {
            if (_form.LatestPhotoPath != null) CopyToClipboard(_form.LatestPhotoPath);
        };
        _form.OpenFolderRequested += (_, _) => OpenFolder();
        _form.OpenReleaseRequested += (_, _) => OpenUrl(UpdateChecker.ReleasePageUrl);
        _form.FormClosing += (_, e) =>
        {
            if (_exiting) return;
            if (e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                _form.Hide();
                if (!_hiddenHintShown)
                {
                    _hiddenHintShown = true;
                    _tray.ShowBalloonTip(
                        4000,
                        "SnapBridge is still running",
                        "Photos still arrive. Click the camera icon in the notification area to open the window.",
                        ToolTipIcon.Info);
                }
            }
        };

        _server.PhotoReceived += OnPhotoReceived;
        _server.SendersChanged += OnSendersChanged;

        _form.RefreshAll();
        _server.Start();
        _mdns.Start();

        _updates = new UpdateChecker();
        _updates.UpdateAvailable += info =>
        {
            var key = info.Version;
            if (key == _lastUpdateKey) return;
            _lastUpdateKey = key;
            Post(() => _form.ShowUpdate(info));
        };
        _updates.Start();

        _statusTimer = new System.Windows.Forms.Timer { Interval = 3000 };
        _statusTimer.Tick += (_, _) => RefreshStatus();
        _statusTimer.Start();
        RefreshStatus();
    }

    // MARK: - Services

    private static string DeviceName()
    {
        var name = (Environment.MachineName ?? "").Trim();
        return name.Length == 0 ? "SnapBridge Windows" : name;
    }

    private IEnumerable<KeyValuePair<string, string>> TxtEntries()
    {
        return new[]
        {
            new KeyValuePair<string, string>("app", "snapbridge"),
            new KeyValuePair<string, string>("id", _state.DeviceId),
            new KeyValuePair<string, string>("name", DeviceName()),
        };
    }

    private void RefreshStatus()
    {
        Post(() => _form.SetReceiverStatus(_server.IsRunning, _mdns.IsRunning, _server.LastError));
    }

    private void Post(Action action)
    {
        if (_form.IsDisposed) return;
        try
        {
            if (_form.InvokeRequired)
            {
                _form.BeginInvoke(action);
            }
            else
            {
                action();
            }
        }
        catch
        {
            // The form can close while a background event is on its way.
        }
    }

    private void OnPhotoReceived(ReceivedPhoto photo)
    {
        Post(() =>
        {
            _form.ShowPhoto(photo);
            CopyToClipboard(photo.Path);
            try
            {
                _tray.ShowBalloonTip(
                    3000,
                    "Photo received",
                    $"From {photo.Sender.DisplayName}. The photo is on the clipboard and in your SnapBridge folder.",
                    ToolTipIcon.Info);
            }
            catch
            {
            }
        });
    }

    private void OnSendersChanged()
    {
        Post(() => _form.RefreshSenders());
    }

    // MARK: - Window, folders, clipboard

    private void ShowWindow()
    {
        if (_form.IsDisposed) return;
        _form.Show();
        if (_form.WindowState == FormWindowState.Minimized)
        {
            _form.WindowState = FormWindowState.Normal;
        }
        _form.Activate();
        _form.BringToFront();
        _form.RefreshAll();
        RefreshStatus();
    }

    private void OpenFolder()
    {
        try
        {
            Directory.CreateDirectory(_state.RecentDirectory);
            Process.Start(new ProcessStartInfo("explorer.exe", $"\"{_state.RecentDirectory}\"") { UseShellExecute = true });
        }
        catch
        {
        }
    }

    private static void OpenUrl(string url)
    {
        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch
        {
        }
    }

    /// <summary>Puts the photo on the clipboard as an image and as a file.</summary>
    private static void CopyToClipboard(string path)
    {
        try
        {
            using var stream = File.OpenRead(path);
            using var source = Image.FromStream(stream);
            var image = new Bitmap(source);
            var data = new DataObject();
            data.SetImage(image);
            data.SetFileDropList(new StringCollection { path });
            for (var attempt = 0; attempt < 3; attempt++)
            {
                try
                {
                    Clipboard.SetDataObject(data, true);
                    return;
                }
                catch (ExternalException)
                {
                    Thread.Sleep(80);
                }
            }
        }
        catch
        {
            // Another app can hold the clipboard. The photo is still saved to disk.
        }
    }

    // MARK: - Exit

    private void ExitApp()
    {
        if (_exiting) return;
        _exiting = true;
        CloseEverything();
        ExitThread();
    }

    private void CloseEverything()
    {
        try { _statusTimer?.Stop(); _statusTimer?.Dispose(); } catch { }
        try { _updates?.Dispose(); } catch { }
        try { _server?.Dispose(); } catch { }
        try { _mdns?.Dispose(); } catch { }
        try
        {
            _tray.Visible = false;
            _tray.Dispose();
        }
        catch
        {
        }
        try
        {
            if (!_form.IsDisposed)
            {
                _form.Hide();
                _form.Dispose();
            }
        }
        catch
        {
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing && !_exiting)
        {
            _exiting = true;
            CloseEverything();
        }
        base.Dispose(disposing);
    }
}
