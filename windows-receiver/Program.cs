using System.Windows.Forms;

namespace SnapBridge;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        using var mutex = new Mutex(true, "Local\\SnapBridgeWindowsReceiver", out var created);
        if (!created)
        {
            MessageBox.Show(
                "SnapBridge is already running. Look for the camera icon in the notification area.",
                "SnapBridge",
                MessageBoxButtons.OK,
                MessageBoxIcon.Information);
            return;
        }

        Application.SetHighDpiMode(HighDpiMode.PerMonitorV2);
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new TrayContext());
    }
}
