using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace SnapBridge;

/// <summary>Colors, fonts and small drawing helpers for the Windows window.</summary>
internal static class Theme
{
    public static readonly Color Background = Color.FromArgb(11, 20, 26);
    public static readonly Color Card = Color.FromArgb(19, 34, 44);
    public static readonly Color CardInset = Color.FromArgb(15, 30, 40);
    public static readonly Color Border = Color.FromArgb(31, 52, 65);
    public static readonly Color Text = Color.FromArgb(230, 241, 245);
    public static readonly Color Muted = Color.FromArgb(143, 166, 178);
    public static readonly Color Accent = Color.FromArgb(45, 212, 191);
    public static readonly Color AccentDark = Color.FromArgb(6, 35, 31);
    public static readonly Color Button = Color.FromArgb(30, 52, 66);
    public static readonly Color Good = Color.FromArgb(52, 211, 153);
    public static readonly Color Bad = Color.FromArgb(248, 113, 113);

    public static readonly Font Title = new("Segoe UI", 20F, FontStyle.Bold);
    public static readonly Font Subtitle = new("Segoe UI", 9.5F);
    public static readonly Font Section = new("Segoe UI", 8.5F, FontStyle.Bold);
    public static readonly Font Body = new("Segoe UI", 10F);
    public static readonly Font BodyBold = new("Segoe UI", 10.5F, FontStyle.Bold);
    public static readonly Font Small = new("Segoe UI", 9F);
    public static readonly Font Code = new("Consolas", 36F, FontStyle.Bold);
    public static readonly Font ButtonFont = new("Segoe UI", 9.5F, FontStyle.Bold);

    public static GraphicsPath RoundedRect(Rectangle bounds, int radius)
    {
        var path = new GraphicsPath();
        var d = radius * 2;
        path.AddArc(bounds.X, bounds.Y, d, d, 180, 90);
        path.AddArc(bounds.Right - d, bounds.Y, d, d, 270, 90);
        path.AddArc(bounds.Right - d, bounds.Bottom - d, d, d, 0, 90);
        path.AddArc(bounds.X, bounds.Bottom - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }

    public static Button MakeButton(string text, bool primary)
    {
        var button = new Button
        {
            Text = text,
            FlatStyle = FlatStyle.Flat,
            BackColor = primary ? Accent : Button,
            ForeColor = primary ? AccentDark : Text,
            Font = ButtonFont,
            Cursor = Cursors.Hand,
            TabStop = true,
        };
        button.FlatAppearance.BorderSize = 0;
        button.FlatAppearance.MouseOverBackColor = primary ? Color.FromArgb(94, 234, 212) : Color.FromArgb(38, 64, 80);
        button.FlatAppearance.MouseDownBackColor = primary ? Color.FromArgb(20, 184, 166) : Color.FromArgb(24, 44, 56);
        return button;
    }

    public static Label MakeLabel(string text, Font font, Color color, int x, int y, int width, int height)
    {
        return new Label
        {
            Text = text,
            Font = font,
            ForeColor = color,
            BackColor = Card,
            AutoSize = false,
            Location = new Point(x, y),
            Size = new Size(width, height),
            TextAlign = ContentAlignment.MiddleLeft,
            UseMnemonic = false,
        };
    }

    /// <summary>The app logo, used for the tray and the window.</summary>
    public static Icon CreateCameraIcon()
    {
        try
        {
            var exe = Environment.ProcessPath;
            if (!string.IsNullOrEmpty(exe))
            {
                var icon = Icon.ExtractAssociatedIcon(exe);
                if (icon != null) return icon;
            }
        }
        catch
        {
            // Fall back to the drawn camera icon below.
        }
        using var bmp = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using (var bg = new SolidBrush(Accent))
            using (var path = RoundedRect(new Rectangle(1, 1, 30, 30), 8))
            {
                g.FillPath(bg, path);
            }
            using var white = new SolidBrush(Color.White);
            using (var path = RoundedRect(new Rectangle(6, 10, 20, 14), 3))
            {
                g.FillPath(white, path);
            }
            g.FillRectangle(white, 12, 7, 8, 5);
            using (var lens = new SolidBrush(Color.FromArgb(13, 148, 136)))
            {
                g.FillEllipse(lens, 11, 12, 10, 10);
            }
            g.FillEllipse(white, 14, 15, 4, 4);
        }
        return Icon.FromHandle(bmp.GetHicon());
    }
}

/// <summary>A rounded card panel with a subtle border.</summary>
internal sealed class Card : Panel
{
    public Card()
    {
        SetStyle(
            ControlStyles.AllPaintingInWmPaint |
            ControlStyles.UserPaint |
            ControlStyles.OptimizedDoubleBuffer |
            ControlStyles.ResizeRedraw,
            true);
        BackColor = Theme.Background;
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        var rect = new Rectangle(0, 0, Width - 1, Height - 1);
        using var path = Theme.RoundedRect(rect, 14);
        using var fill = new SolidBrush(Theme.Card);
        e.Graphics.FillPath(fill, path);
        using var pen = new Pen(Theme.Border);
        e.Graphics.DrawPath(pen, path);
    }
}
