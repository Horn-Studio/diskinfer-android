using System.Text;
using Diskinfer.Models;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Diskinfer.Views;

public sealed partial class ClusterPage : Page
{
    private MainWindow Shell => App.Shell!;
    private EventHandler<StateSnapshot>? _handler;
    private bool _busy;

    public ClusterPage()
    {
        InitializeComponent();
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        _handler ??= (_, s) => DispatcherQueue.TryEnqueue(() => Render(s));
        Shell.StateUpdated += _handler;
        Render(Shell.LastState);
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        if (_handler is not null) Shell.StateUpdated -= _handler;
    }

    private void Role_Checked(object sender, RoutedEventArgs e)
    {
        if (WorkerFields is null) return;
        var worker = WorkerRadio?.IsChecked == true;
        WorkerFields.Visibility = worker ? Visibility.Visible : Visibility.Collapsed;
        CodeField.Visibility = worker ? Visibility.Visible : Visibility.Collapsed;
        StartClusterButton.Content = worker ? "加入协同组" : "创建协同组";
    }

    private void Render(StateSnapshot s)
    {
        var c = s.Cluster;
        ClusterMessage.Text = c.Message;
        MasterSplitText.Text = c.MasterSplit > 0 ? c.MasterSplit.ToString() : "—";
        PeerList.ItemsSource = c.Peers;
        TransferBar.Value = Math.Clamp(c.TransferProgress, 0, 1);
        TransferText.Text = string.IsNullOrWhiteSpace(c.TransferError)
            ? c.TransferMessage
            : "错误：" + c.TransferError;
        if (c.PleError.Length > 0) PleStatus.Text = "PLE 错误：" + c.PleError;
        else if (c.PleEnabled) PleStatus.Text = $"PLE {c.PleIndex + 1}/{c.PleCount} · 本机行 {c.PleLocalStart}..{c.PleLocalEnd} · 端口 {c.PleServePort}";
        else PleStatus.Text = c.PleMessage;
        PleCheck.IsChecked = c.PleEnabled || PleCheck.IsChecked == true;

        var master = c.Role == "master";
        if (!_busy)
        {
            if (c.Role == "master") MasterRadio.IsChecked = true;
            else if (c.Role == "worker") WorkerRadio.IsChecked = true;
        }
        InferenceButton.IsEnabled = master && c.Peers.Count > 0 && !_busy;
        DistributeButton.IsEnabled = master && c.Peers.Count > 0 && !_busy;
        DistributeShardButton.IsEnabled = master && c.Peers.Count > 0 && !_busy;
        PleCheck.IsEnabled = master && !_busy;
        MasterRadio.IsEnabled = c.Role == "none" && !_busy;
        WorkerRadio.IsEnabled = c.Role == "none" && !_busy;
        StartClusterButton.IsEnabled = !_busy;

        var sb = new StringBuilder();
        sb.AppendLine($"角色：{c.RoleText}  组：{(string.IsNullOrWhiteSpace(c.Group) ? "—" : c.Group)}  端口：{c.Port}");
        if (c.Role == "master")
            sb.AppendLine($"主设备负责层：{c.MasterSplit + 1}..{Math.Max(c.MasterSplit + 1, c.TotalLayers - 1)}");
        if (c.PleEnabled)
            sb.AppendLine($"PLE：{c.PleIndex + 1}/{c.PleCount} 片 · 服务端口 {c.PleServePort}");
        PlanText.Text = c.Role == "master"
            ? string.Join("\n", c.Peers.Select((p, i) => $"{p.Name}  →  0..{c.MasterSplit}  （加权分配）"))
            : "等待主设备下发分层计划";
        StatusText.Text = sb.ToString().TrimEnd();
    }

    private async void StartCluster_Click(object sender, RoutedEventArgs e)
    {
        _busy = true;
        try
        {
            if (WorkerRadio.IsChecked == true)
            {
                if (string.IsNullOrWhiteSpace(HostBox.Text)) { ClusterMessage.Text = "请填写主设备 IP"; return; }
                await Shell.Client.PostJsonAsync("api/cluster/worker", new
                {
                    host = HostBox.Text.Trim(),
                    port = (int)PortBox.Value,
                    code = CodeBox.Text?.Trim() ?? "",
                });
                ClusterMessage.Text = "已加入协同组，等待主设备调度";
            }
            else
            {
                await Shell.Client.PostJsonAsync("api/cluster/master", new
                {
                    group = GroupBox.Text?.Trim() ?? "",
                    port = (int)PortBox.Value,
                });
                ClusterMessage.Text = "协同组已创建，等待副设备加入";
            }
        }
        catch (Exception ex) { ClusterMessage.Text = "操作失败：" + ex.Message; }
        finally { _busy = false; }
    }

    private async void Discover_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var r = await Shell.Client.PostJsonAsync("api/cluster/discover");
            var found = r.Arr("found");
            DiscoveredText.Text = found.Count == 0
                ? "未发现设备"
                : "发现：" + string.Join("；", found.Select(f => $"{f.Str("name")} {f.Str("address")}"));
        }
        catch (Exception ex) { DiscoveredText.Text = "发现失败：" + ex.Message; }
    }

    private async void StopCluster_Click(object sender, RoutedEventArgs e)
    {
        try { await Shell.Client.PostJsonAsync("api/cluster/stop"); ClusterMessage.Text = "已停止组网"; }
        catch (Exception ex) { ClusterMessage.Text = "停止失败：" + ex.Message; }
    }

    private async void StartInference_Click(object sender, RoutedEventArgs e)
    {
        _busy = true;
        InferenceButton.IsEnabled = false;
        try
        {
            var ple = PleCheck.IsChecked == true;
            ClusterMessage.Text = ple ? "正在准备 PLE 词表拆分并启动协同推理…" : "正在启动协同推理…";
            await Shell.Client.PostJsonAsync("api/cluster/start", new
            {
                total_layers = (int)TotalLayersBox.Value,
                ple,
            });
            ClusterMessage.Text = ple ? "已下发计划（PLE 词表拆分已开启）" : "已下发协同推理计划";
        }
        catch (Exception ex) { ClusterMessage.Text = "启动失败：" + ex.Message; }
        finally { _busy = false; }
    }

    private async void StopInference_Click(object sender, RoutedEventArgs e)
    {
        try { await Shell.Client.PostJsonAsync("api/cluster/stop-inference"); ClusterMessage.Text = "已停止协同推理"; }
        catch (Exception ex) { ClusterMessage.Text = "停止失败：" + ex.Message; }
    }

    private async void Distribute_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            TransferText.Text = "正在分发完整模型…";
            await Shell.Client.PostJsonAsync("api/cluster/distribute");
            TransferText.Text = "模型分发完成";
        }
        catch (Exception ex) { TransferText.Text = "分发失败：" + ex.Message; }
    }

    private async void DistributeShard_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            TransferText.Text = "正在分发按层分片…";
            await Shell.Client.PostJsonAsync("api/cluster/distribute-shard", new { split = (int)TotalLayersBox.Value - 3 });
            TransferText.Text = "按层分片分发完成";
        }
        catch (Exception ex) { TransferText.Text = "分发失败：" + ex.Message; }
    }
}
