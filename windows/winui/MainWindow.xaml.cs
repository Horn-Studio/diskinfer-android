using System.Diagnostics;
using Diskinfer.Models;
using Diskinfer.Services;
using Diskinfer.Views;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Graphics;

namespace Diskinfer;

public sealed partial class MainWindow : Window
{
    public BackendClient Client { get; private set; } = null!;
    public BackendHost Host { get; } = new();
    public StateSnapshot LastState { get; private set; } = new();
    public event EventHandler<StateSnapshot>? StateUpdated;

    private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromSeconds(2) };
    private readonly Dictionary<string, Page> _pages = new();
    private readonly string? _iconPath;

    public MainWindow()
    {
        InitializeComponent();
        ExtendsContentIntoTitleBar = true;
        SetTitleBar(TitleBar);

        var appWindow = GetAppWindow();
        if (appWindow is not null)
        {
            // Size relative to the work area so the NavigationView + two-column
            // pages stay comfortable on 125%/150% DPI displays.
            try
            {
                var display = DisplayArea.GetFromWindowId(appWindow.Id, DisplayAreaFallback.Primary);
                var work = display.WorkArea;
                int width = Math.Min(work.Width - 40, Math.Max(1360, (int)(work.Width * 0.92)));
                int height = Math.Min(work.Height - 40, Math.Max(860, (int)(work.Height * 0.92)));
                appWindow.MoveAndResize(new RectInt32(
                    work.X + (work.Width - width) / 2,
                    work.Y + (work.Height - height) / 2,
                    width, height));
            }
            catch (Exception)
            {
                appWindow.Resize(new SizeInt32(1600, 960));
            }
            appWindow.TitleBar.ExtendsContentIntoTitleBar = true;
            appWindow.TitleBar.ButtonBackgroundColor = Colors.Transparent;
            appWindow.TitleBar.ButtonInactiveBackgroundColor = Colors.Transparent;
            appWindow.TitleBar.ButtonForegroundColor = Colors.White;
            _iconPath = FindIconPath();
            if (_iconPath is not null)
            {
                try { appWindow.SetIcon(_iconPath); } catch (Exception) { }
            }
        }

        _timer.Tick += (_, _) => _ = PollAsync();
        Closed += (_, _) =>
        {
            _timer.Stop();
            Host.StopIfOwned();
        };
        _ = BootstrapAsync();
    }

    private AppWindow? GetAppWindow()
    {
        try { return AppWindow.GetFromWindowId(Win32Interop.GetWindowIdFromWindow(WinRT.Interop.WindowNative.GetWindowHandle(this))); }
        catch (Exception) { return null; }
    }

    private static string? FindIconPath()
    {
        foreach (var candidate in new[]
                 {
                     Path.Combine(AppContext.BaseDirectory, "Assets", "diskinfer.ico"),
                     Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico"),
                 })
            if (File.Exists(candidate)) return candidate;
        return null;
    }

    private async Task BootstrapAsync()
    {
        StartupOverlay.Visibility = Visibility.Visible;
        StartupRing.IsActive = true;
        StartupTitle.Text = "正在启动 Diskinfer";
        StartupMessage.Text = "准备本地推理后端…";
        StartupError.Visibility = Visibility.Collapsed;
        RetryButton.Visibility = Visibility.Collapsed;
        var progress = new Progress<string>(m => StartupMessage.Text = m);
        var (ok, message) = await Host.EnsureStartedAsync(progress);
        if (!ok)
        {
            StartupRing.IsActive = false;
            StartupTitle.Text = "后端未就绪";
            StartupMessage.Text = "WinUI 界面需要本地 Python 后端（负责引擎/集群/远程共享）。";
            StartupError.Text = message;
            StartupError.Visibility = Visibility.Visible;
            RetryButton.Visibility = Visibility.Visible;
            FooterStatus.Text = "后端未连接";
            return;
        }
        Client = new BackendClient(Host.BaseUrl);
        _timer.Start();
        var first = await TryPollAsync();
        StartupOverlay.Visibility = Visibility.Collapsed;
        Nav.SelectedItem = Nav.MenuItems[0];
        Navigate("home");
        if (first is null)
        {
            FooterStatus.Text = "后端已启动，但状态读取失败";
        }
    }

    private async void RetryButton_Click(object sender, RoutedEventArgs e)
    {
        await BootstrapAsync();
    }

    private async Task<StateSnapshot?> TryPollAsync()
    {
        try
        {
            var state = await Client.GetStateAsync();
            LastState = state;
            UpdateStatus(state);
            StateUpdated?.Invoke(this, state);
            return state;
        }
        catch (Exception ex)
        {
            FooterStatus.Text = "后端连接失败：" + ex.Message;
            return null;
        }
    }

    private async Task PollAsync()
    {
        if (Client is null) return;
        await TryPollAsync();
    }

    private void UpdateStatus(StateSnapshot s)
    {
        TitleStatus.Text = s.Engine.Running
            ? $"引擎运行中 · {s.Engine.Port} · {(string.IsNullOrWhiteSpace(s.Engine.ModelName) ? "模型已加载" : s.Engine.ModelName)}"
            : "引擎未启动";
        FooterStatus.Text = $"{s.Cluster.RoleText} · {(s.Engine.Running ? "推理引擎就绪" : "推理引擎空闲")} · 模型 {(s.Selected?.DisplayName ?? "未选择")}";
        FooterRight.Text = $"{s.Models.Count} 个模型 · 后端 {Host.BaseUrl}";
        VersionText.Text = $"WinUI 3 · 1.3.0";
    }

    public async Task<(bool ok, string message)> RestartBackendAsync()
    {
        _timer.Stop();
        FooterStatus.Text = "正在重启后端…";
        var progress = new Progress<string>(m => FooterStatus.Text = m);
        var (ok, message) = await Host.RestartAsync(progress);
        if (ok)
        {
            Client = new BackendClient(Host.BaseUrl);
            _timer.Start();
            var state = await TryPollAsync();
            if (state is not null)
                FooterStatus.Text = "后端已重启 · " + (state.Engine.Running ? "引擎运行中" : "引擎空闲");
        }
        else
        {
            FooterStatus.Text = "后端重启失败：" + message;
        }
        return (ok, message);
    }

    private void Nav_SelectionChanged(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        if (args.SelectedItem is NavigationViewItem item && item.Tag is string tag)
            Navigate(tag);
    }

    public void Navigate(string tag)
    {
        if (!_pages.TryGetValue(tag, out var page))
        {
            page = tag switch
            {
                "chat" => new ChatPage(),
                "models" => new ModelsPage(),
                "remote" => new RemotePage(),
                "cluster" => new ClusterPage(),
                "logs" => new LogsPage(),
                "backend" => new BackendPage(),
                "settings" => new SettingsPage(),
                _ => new HomePage(),
            };
            _pages[tag] = page;
        }
        if (!ReferenceEquals(ContentFrame.Content, page)) ContentFrame.Content = page;
        foreach (var item in Nav.MenuItems.OfType<NavigationViewItem>())
            if ((string?)item.Tag == tag) Nav.SelectedItem = item;
        foreach (var item in Nav.FooterMenuItems.OfType<NavigationViewItem>())
            if ((string?)item.Tag == tag) Nav.SelectedItem = item;
    }
}
