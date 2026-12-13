using System.Diagnostics;
using Diskinfer.Models;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Diskinfer.Views;

public sealed partial class BackendPage : Page
{
    private MainWindow Shell => App.Shell!;
    private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromSeconds(2) };
    private bool _busy;

    public BackendPage()
    {
        InitializeComponent();
        Loaded += (_, _) => { _ = RefreshAsync(); _timer.Start(); };
        Unloaded += (_, _) => _timer.Stop();
        _timer.Tick += (_, _) => _ = RefreshAsync(silent: true);
    }

    private async Task RefreshAsync(bool silent = false)
    {
        if (_busy) return;
        try
        {
            var state = await Shell.Client.GetStateAsync();
            var infoRoot = await Shell.Client.GetJsonAsync("api/backend/info");
            var info = infoRoot.Obj("backend");
            AddressText.Text = "API 地址：" + Shell.Host.BaseUrl + "   ·   Web 备用界面：http://127.0.0.1:" + HostPort(state);
            RuntimeText.Text = info is { } b
                ? $"Python {b.Str("python")} · PID {b.Int("pid")} · {b.Str("platform")}\n启动时间：{FormatTime(b.Dbl("started_at"))}"
                : "后端信息不可用";
            ProcessText.Text = Shell.Host.OwnsProcess
                ? $"进程归属：由本窗口启动（关闭窗口会结束后端） · PID {Shell.Host.ProcessId}"
                : "进程归属：复用已在运行的后端（关闭窗口不会结束后端）";
            HealthBadge.Background = (Brush)Application.Current.Resources["AppAccentSoftBrush"];
            HealthText.Text = "在线";
            PathsText.Text =
                $"后端目录  {info?.Str("cwd") ?? Shell.Host.RootDir}\n" +
                $"配置文件  {state.CfgStr("config_path")}\n" +
                $"日志目录  {info?.Str("logs_dir") ?? ""}\n" +
                $"引擎路径  {state.CfgStr("engine_path")}\n" +
                $"Web 端口  {state.CfgInt("web_port")} · 引擎 API 端口 {state.CfgInt("engine_api_port")}\n" +
                $"引擎状态  {(state.Engine.Running ? "运行中" : "未启动")} · Worker {(state.Worker.Running ? "运行中" : "未启动")}";
            TailBox.Text = Shell.Host.Tail();
            if (!silent) ActionMessage.Text = "";
        }
        catch (Exception ex)
        {
            HealthBadge.Background = new SolidColorBrush(Windows.UI.Color.FromArgb(80, 255, 107, 129));
            HealthText.Text = "离线";
            ActionMessage.Text = "后端不可达：" + ex.Message;
        }
    }

    private static int HostPort(Models.StateSnapshot state) => state.CfgInt("web_port", 8765);

    private static string FormatTime(double unix) =>
        unix <= 0 ? "—" : DateTimeOffset.FromUnixTimeSeconds((long)unix).LocalDateTime.ToString("yyyy-MM-dd HH:mm:ss");

    private async void Health_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            await Shell.Client.GetJsonAsync("health");
            ActionMessage.Text = "健康检查通过：" + DateTime.Now.ToString("HH:mm:ss");
        }
        catch (Exception ex) { ActionMessage.Text = "健康检查失败：" + ex.Message; }
    }

    private async void Refresh_Click(object sender, RoutedEventArgs e) => await RefreshAsync();

    private async void Restart_Click(object sender, RoutedEventArgs e)
    {
        if (_busy) return;
        _busy = true;
        ActionMessage.Text = "正在重启后端，请稍候…";
        try
        {
            var (ok, message) = await Shell.RestartBackendAsync();
            ActionMessage.Text = ok ? "后端已重启，PID " + Shell.Host.ProcessId : "重启失败：" + message;
            await RefreshAsync(silent: true);
        }
        catch (Exception ex) { ActionMessage.Text = "重启失败：" + ex.Message; }
        finally { _busy = false; }
    }

    private void OpenConfigDir_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var path = Path.GetDirectoryName(Shell.Client is null ? "" : Shell.Host.RootDir + "\\config.json");
            if (string.IsNullOrEmpty(path)) path = Shell.Host.RootDir;
            Process.Start(new ProcessStartInfo("explorer.exe", path) { UseShellExecute = true });
        }
        catch (Exception ex) { ActionMessage.Text = "打开目录失败：" + ex.Message; }
    }

    private void OpenLogsDir_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var dir = Path.Combine(Shell.Host.RootDir, "logs");
            Directory.CreateDirectory(dir);
            Process.Start(new ProcessStartInfo("explorer.exe", dir) { UseShellExecute = true });
        }
        catch (Exception ex) { ActionMessage.Text = "打开目录失败：" + ex.Message; }
    }

    private void CopyApi_Click(object sender, RoutedEventArgs e)
    {
        Ui.Copy(Shell.Host.BaseUrl);
        ActionMessage.Text = "已复制 API 地址";
    }

    private void OpenWeb_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var port = Shell.LastState.CfgInt("web_port", 8765);
            Process.Start(new ProcessStartInfo("http://127.0.0.1:" + port) { UseShellExecute = true });
        }
        catch (Exception ex) { ActionMessage.Text = "打开失败：" + ex.Message; }
    }
}
