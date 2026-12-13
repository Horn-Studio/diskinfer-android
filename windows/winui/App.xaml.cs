using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Diskinfer;

public partial class App : Application
{
    public static MainWindow? Shell { get; private set; }

    private static void Log(string message)
    {
        try
        {
            var path = Path.Combine(Path.GetTempPath(), "diskinfer-winui-crash.log");
            File.AppendAllText(path, DateTime.Now.ToString("HH:mm:ss.fff") + " " + message + Environment.NewLine);
        }
        catch (Exception) { }
    }

    public App()
    {
        Log("App ctor");
        UnhandledException += (_, e) =>
        {
            Log("UnhandledException: " + e.Exception);
            e.Handled = false;
        };
        InitializeComponent();
        Log("App initialized");
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        Log("OnLaunched begin");
        try
        {
            Shell = new MainWindow();
            Log("MainWindow created");
            Shell.Activate();
            Log("MainWindow activated");
        }
        catch (Exception ex)
        {
            Log("OnLaunched failed: " + ex);
            throw;
        }
    }
}
