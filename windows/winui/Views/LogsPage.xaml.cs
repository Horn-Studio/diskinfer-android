using System.Text;
using Diskinfer.Models;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Diskinfer.Views;

public sealed partial class LogsPage : Page
{
    private MainWindow Shell => App.Shell!;
    private readonly StringBuilder _text = new();
    private long _since;
    private bool _polling;

    public LogsPage()
    {
        InitializeComponent();
        Loaded += (_, _) => _ = PollAsync();
        Unloaded += (_, _) => { };
    }

    private async Task PollAsync()
    {
        if (_polling) return;
        _polling = true;
        try
        {
            while (IsLoaded)
            {
                try
                {
                    var lines = await Shell.Client.GetLogsAsync(_since);
                    if (lines.Count > 0)
                    {
                        foreach (var line in lines)
                        {
                            _since = Math.Max(_since, line.Id);
                            _text.AppendLine($"[{line.Stream}] {line.Text}");
                        }
                        if (_text.Length > 400_000) _text.Remove(0, _text.Length - 300_000);
                        LogBox.Text = _text.ToString();
                        if (AutoScrollCheck.IsChecked == true) LogBox.Select(LogBox.Text.Length, 0);
                        LogStatus.Text = $"引擎 / 集群 / API 事件 · {lines.Count} 条新增";
                    }
                }
                catch (Exception ex) { LogStatus.Text = "读取日志失败：" + ex.Message; }
                await Task.Delay(900);
            }
        }
        finally { _polling = false; }
    }

    private async void WorkerLogs_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var root = await Shell.Client.GetWorkerLogsAsync();
            if (root.Obj("worker") is { } w)
            {
                _text.AppendLine("===== Worker 日志 =====");
                foreach (var line in w.Arr("logs"))
                    _text.AppendLine(line.ValueKind == System.Text.Json.JsonValueKind.String ? line.GetString() : line.ToString());
                LogBox.Text = _text.ToString();
                if (AutoScrollCheck.IsChecked == true) LogBox.Select(LogBox.Text.Length, 0);
            }
        }
        catch (Exception ex) { LogStatus.Text = "Worker 日志读取失败：" + ex.Message; }
    }

    private void Clear_Click(object sender, RoutedEventArgs e)
    {
        _text.Clear();
        LogBox.Text = "";
    }
}
