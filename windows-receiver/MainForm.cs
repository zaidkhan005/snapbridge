using System.Drawing;
using System.Windows.Forms;

namespace SnapBridge;

/// <summary>The receiver window. It can be closed; the app stays in the tray.</summary>
public sealed class MainForm : Form
{
    private sealed class SenderItem
    {
        public SenderInfo Sender { get; }
        public SenderItem(SenderInfo sender) { Sender = sender; }
        public override string ToString() => $"{Sender.DisplayName}  ({Sender.Id})";
    }

    private readonly AppState _state;

    private readonly Label _statusDot = new();
    private readonly Label _statusTitle = new();
    private readonly Label _statusDetail = new();
    private readonly Label _codeLabel = new();
    private readonly Label _chosenLabel = new();
    private readonly ListBox _sendersList = new();
    private readonly Button _newCodeButton = Theme.MakeButton("New code", primary: true);
    private readonly Button _chooseButton = Theme.MakeButton("Choose", primary: false);
    private readonly Button _clearButton = Theme.MakeButton("Clear", primary: false);
    private readonly PictureBox _photoBox = new();
    private readonly Label _photoFrom = new();
    private readonly Label _photoTime = new();
    private readonly Button _copyButton = Theme.MakeButton("Copy again", primary: false);
    private readonly Button _folderButton = Theme.MakeButton("Open folder", primary: false);
    private readonly Label _footerHint = new();
    private readonly Button _updateButton = Theme.MakeButton("Update available", primary: true);

    public event EventHandler? NewCodeRequested;
    public event EventHandler? ClearSenderRequested;
    public event EventHandler<string>? SelectSenderRequested;
    public event EventHandler? CopyLatestRequested;
    public event EventHandler? OpenFolderRequested;
    public event EventHandler? OpenReleaseRequested;

    public string? LatestPhotoPath { get; private set; }

    public MainForm(AppState state)
    {
        _state = state;
        Text = "SnapBridge Receiver";
        Icon = Theme.CreateCameraIcon();
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(540, 800);
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = Theme.Background;
        ForeColor = Theme.Text;
        Font = Theme.Body;

        BuildHeader();
        BuildStatusCard();
        BuildPairingCard();
        BuildSendersCard();
        BuildPhotoCard();
        BuildFooter();
    }

    // MARK: - Layout

    private void BuildHeader()
    {
        var title = Theme.MakeLabel("SnapBridge Receiver", Theme.Title, Theme.Text, 24, 16, 492, 36);
        title.BackColor = Theme.Background;
        var subtitle = Theme.MakeLabel(
            "Receive photos from SnapBridge shutter and receiver apps on the same network.",
            Theme.Subtitle, Theme.Muted, 24, 52, 492, 20);
        subtitle.BackColor = Theme.Background;
        Controls.Add(title);
        Controls.Add(subtitle);
    }

    private void BuildStatusCard()
    {
        var card = new Card { Location = new Point(24, 82), Size = new Size(492, 86) };
        Controls.Add(card);

        _statusDot.Text = "●";
        _statusDot.Font = new Font("Segoe UI", 14F);
        _statusDot.ForeColor = Theme.Accent;
        _statusDot.BackColor = Theme.Card;
        _statusDot.AutoSize = false;
        _statusDot.Location = new Point(16, 24);
        _statusDot.Size = new Size(22, 28);
        _statusDot.TextAlign = ContentAlignment.MiddleCenter;

        _statusTitle.Text = "Receiver is off";
        _statusTitle.Font = new Font("Segoe UI", 12F, FontStyle.Bold);
        _statusTitle.ForeColor = Theme.Text;
        _statusTitle.BackColor = Theme.Card;
        _statusTitle.AutoSize = false;
        _statusTitle.Location = new Point(42, 16);
        _statusTitle.Size = new Size(430, 26);
        _statusTitle.TextAlign = ContentAlignment.MiddleLeft;

        _statusDetail.Text = $"Port {SnapBridgeHttpServer.DefaultPort}";
        _statusDetail.Font = Theme.Small;
        _statusDetail.ForeColor = Theme.Muted;
        _statusDetail.BackColor = Theme.Card;
        _statusDetail.AutoSize = false;
        _statusDetail.Location = new Point(42, 44);
        _statusDetail.Size = new Size(430, 24);
        _statusDetail.TextAlign = ContentAlignment.MiddleLeft;

        card.Controls.Add(_statusDot);
        card.Controls.Add(_statusTitle);
        card.Controls.Add(_statusDetail);
    }

    private void BuildPairingCard()
    {
        var card = new Card { Location = new Point(24, 178), Size = new Size(492, 136) };
        Controls.Add(card);

        var section = Theme.MakeLabel("PAIRING", Theme.Section, Theme.Accent, 18, 12, 200, 18);
        _codeLabel.Text = "000000";
        _codeLabel.Font = Theme.Code;
        _codeLabel.ForeColor = Theme.Text;
        _codeLabel.BackColor = Theme.Card;
        _codeLabel.AutoSize = false;
        _codeLabel.Location = new Point(16, 28);
        _codeLabel.Size = new Size(320, 62);
        _codeLabel.TextAlign = ContentAlignment.MiddleLeft;
        _codeLabel.UseMnemonic = false;

        _newCodeButton.Location = new Point(372, 42);
        _newCodeButton.Size = new Size(102, 36);
        _newCodeButton.Click += (_, _) => NewCodeRequested?.Invoke(this, EventArgs.Empty);

        var hint = Theme.MakeLabel(
            "Type this 6-digit code in the sender app. Paired senders stay paired after a new code.",
            Theme.Small, Theme.Muted, 18, 100, 460, 22);

        card.Controls.Add(section);
        card.Controls.Add(_codeLabel);
        card.Controls.Add(_newCodeButton);
        card.Controls.Add(hint);
    }

    private void BuildSendersCard()
    {
        var card = new Card { Location = new Point(24, 324), Size = new Size(492, 168) };
        Controls.Add(card);

        var section = Theme.MakeLabel("YOUR SENDERS", Theme.Section, Theme.Accent, 18, 12, 200, 18);
        _chosenLabel.Text = "Chosen sender: none";
        _chosenLabel.Font = Theme.Body;
        _chosenLabel.ForeColor = Theme.Text;
        _chosenLabel.BackColor = Theme.Card;
        _chosenLabel.AutoSize = false;
        _chosenLabel.Location = new Point(18, 34);
        _chosenLabel.Size = new Size(456, 22);
        _chosenLabel.TextAlign = ContentAlignment.MiddleLeft;
        _chosenLabel.AutoEllipsis = true;

        _sendersList.Location = new Point(18, 64);
        _sendersList.Size = new Size(340, 88);
        _sendersList.BackColor = Theme.CardInset;
        _sendersList.ForeColor = Theme.Text;
        _sendersList.BorderStyle = BorderStyle.None;
        _sendersList.Font = Theme.Body;
        _sendersList.IntegralHeight = false;
        _sendersList.DoubleClick += (_, _) => ChooseSelectedSender();
        _sendersList.SelectedIndexChanged += (_, _) => UpdateButtons();

        _chooseButton.Location = new Point(372, 64);
        _chooseButton.Size = new Size(102, 34);
        _chooseButton.Click += (_, _) => ChooseSelectedSender();

        _clearButton.Location = new Point(372, 106);
        _clearButton.Size = new Size(102, 34);
        _clearButton.Click += (_, _) => ClearSenderRequested?.Invoke(this, EventArgs.Empty);

        card.Controls.Add(section);
        card.Controls.Add(_chosenLabel);
        card.Controls.Add(_sendersList);
        card.Controls.Add(_chooseButton);
        card.Controls.Add(_clearButton);
    }

    private void BuildPhotoCard()
    {
        var card = new Card { Location = new Point(24, 502), Size = new Size(492, 214) };
        Controls.Add(card);

        var section = Theme.MakeLabel("LAST PHOTO", Theme.Section, Theme.Accent, 18, 12, 200, 18);

        _photoBox.Location = new Point(18, 40);
        _photoBox.Size = new Size(208, 156);
        _photoBox.BackColor = Theme.CardInset;
        _photoBox.SizeMode = PictureBoxSizeMode.Zoom;

        _photoFrom.Text = "No photo yet";
        _photoFrom.Font = Theme.BodyBold;
        _photoFrom.ForeColor = Theme.Text;
        _photoFrom.BackColor = Theme.Card;
        _photoFrom.AutoSize = false;
        _photoFrom.Location = new Point(240, 44);
        _photoFrom.Size = new Size(236, 24);
        _photoFrom.TextAlign = ContentAlignment.MiddleLeft;
        _photoFrom.AutoEllipsis = true;

        _photoTime.Text = "New photos appear here and on the clipboard.";
        _photoTime.Font = Theme.Small;
        _photoTime.ForeColor = Theme.Muted;
        _photoTime.BackColor = Theme.Card;
        _photoTime.AutoSize = false;
        _photoTime.Location = new Point(240, 70);
        _photoTime.Size = new Size(236, 22);
        _photoTime.TextAlign = ContentAlignment.MiddleLeft;
        _photoTime.AutoEllipsis = true;

        _copyButton.Location = new Point(240, 106);
        _copyButton.Size = new Size(112, 36);
        _copyButton.Click += (_, _) => CopyLatestRequested?.Invoke(this, EventArgs.Empty);

        _folderButton.Location = new Point(240, 150);
        _folderButton.Size = new Size(112, 36);
        _folderButton.Click += (_, _) => OpenFolderRequested?.Invoke(this, EventArgs.Empty);

        card.Controls.Add(section);
        card.Controls.Add(_photoBox);
        card.Controls.Add(_photoFrom);
        card.Controls.Add(_photoTime);
        card.Controls.Add(_copyButton);
        card.Controls.Add(_folderButton);
    }

    private void BuildFooter()
    {
        _footerHint.Text = "Keep SnapBridge running in the notification area to receive photos.";
        _footerHint.Font = Theme.Small;
        _footerHint.ForeColor = Theme.Muted;
        _footerHint.BackColor = Theme.Background;
        _footerHint.AutoSize = false;
        _footerHint.Location = new Point(24, 730);
        _footerHint.Size = new Size(492, 40);
        _footerHint.TextAlign = ContentAlignment.MiddleLeft;
        Controls.Add(_footerHint);

        _updateButton.Location = new Point(24, 730);
        _updateButton.Size = new Size(492, 40);
        _updateButton.Visible = false;
        _updateButton.Click += (_, _) => OpenReleaseRequested?.Invoke(this, EventArgs.Empty);
        Controls.Add(_updateButton);
    }

    // MARK: - Data updates

    public void RefreshAll()
    {
        _codeLabel.Text = _state.PairingCode;
        RefreshSenders();
        UpdateButtons();

        if (LatestPhotoPath != null && File.Exists(LatestPhotoPath))
        {
            _copyButton.Enabled = true;
        }
        else
        {
            _copyButton.Enabled = false;
        }
    }

    public void RefreshSenders()
    {
        var chosen = _state.SelectedSenderName;
        _chosenLabel.Text = string.IsNullOrEmpty(chosen) ? "Chosen sender: none" : "Chosen sender: " + chosen;

        var selectedId = (_sendersList.SelectedItem as SenderItem)?.Sender.Id;
        _sendersList.BeginUpdate();
        _sendersList.Items.Clear();
        foreach (var sender in _state.KnownSenders)
        {
            _sendersList.Items.Add(new SenderItem(sender));
        }
        if (selectedId != null)
        {
            for (var i = 0; i < _sendersList.Items.Count; i++)
            {
                if (_sendersList.Items[i] is SenderItem item && item.Sender.Id == selectedId)
                {
                    _sendersList.SelectedIndex = i;
                    break;
                }
            }
        }
        _sendersList.EndUpdate();
        UpdateButtons();
    }

    private void UpdateButtons()
    {
        var hasSenders = _sendersList.Items.Count > 0;
        var hasSelection = _sendersList.SelectedItem is SenderItem;
        _chooseButton.Enabled = hasSenders && hasSelection;
        _clearButton.Enabled = hasSenders && !string.IsNullOrEmpty(_state.SelectedSenderId);
    }

    private void ChooseSelectedSender()
    {
        if (_sendersList.SelectedItem is not SenderItem item) return;
        SelectSenderRequested?.Invoke(this, item.Sender.Id);
    }

    public void SetReceiverStatus(bool running, bool mdnsRunning, string? error)
    {
        if (running)
        {
            _statusDot.ForeColor = Theme.Good;
            _statusTitle.Text = "Receiver is on";
            var addresses = MdnsResponder.LocalIPv4Addresses();
            var addressText = addresses.Count > 0
                ? string.Join(", ", addresses.Select(a => a.ToString()))
                : "no network address yet";
            var discovery = mdnsRunning ? "" : "  •  Automatic discovery is off";
            _statusDetail.Text = $"Port {SnapBridgeHttpServer.DefaultPort}  •  {addressText}{discovery}";
        }
        else
        {
            _statusDot.ForeColor = Theme.Bad;
            _statusTitle.Text = "Receiver is off";
            _statusDetail.Text = string.IsNullOrEmpty(error)
                ? $"Port {SnapBridgeHttpServer.DefaultPort} is not open. It retries every 3 seconds."
                : $"Port {SnapBridgeHttpServer.DefaultPort}: {error}";
        }
        _statusDetail.Location = new Point(42, 44);
        _statusDetail.Size = new Size(438, 32);
    }

    public void ShowPhoto(ReceivedPhoto photo)
    {
        LatestPhotoPath = photo.Path;
        try
        {
            using var stream = File.OpenRead(photo.Path);
            using var source = Image.FromStream(stream);
            var bitmap = new Bitmap(source);
            var old = _photoBox.Image;
            _photoBox.Image = bitmap;
            old?.Dispose();
        }
        catch
        {
        }

        var from = photo.Sender.IsValid ? photo.Sender.DisplayName : "a sender";
        _photoFrom.Text = "From " + from;
        _photoTime.Text = "Received at " + photo.ReceivedAt.ToString("HH:mm:ss");
        RefreshSenders();
        _copyButton.Enabled = true;
    }

    public void ShowUpdate(UpdateInfo info)
    {
        _updateButton.Text = $"Version {info.Version} is available. Click to open the download page.";
        _updateButton.Visible = true;
        _footerHint.Visible = false;
    }
}
