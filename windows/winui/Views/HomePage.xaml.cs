using System.Text;
using Diskinfer.Models;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Diskinfer.Views;

public sealed partial class HomePage : Page
{
    private MainWindow Shell => App.Shell!;
    private EventHandler<StateSnapshot>? _handler;

    public HomePage()
    {
        InitializeComponent();
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        _handler ??= (_, s) => DispatcherQueue.TryEnqueue(() => Render(s));
        Shell.StateUpdated += _handler;
        if (Shell.LastState.Models.Count > 0) Render(Shell.LastState);
        _ = RefreshAsync();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        if (_handler is not null) Shell.StateUpdated -= _handler;
    }

    private async Task RefreshAsync()
    {
        try
        {
            var s = await Shell.Client.GetStateAsync();
            Render(s);
        }
        catch (Exception ex) { ActionMessage.Text = "刷新失败：" + ex.Message; }
    }

    private void Render(StateSnapshot s)
    {
        EngineValue.Text = s.Engine.Running ? "运行中" : "未启动";
        EngineMeta.Text = s.Engine.Running
            ? $"端口 {s.Engine.Port} · {(string.IsNullOrWhiteSpace(s.Engine.ModelName) ? "模型已加载" : s.Engine.ModelName)}"
            : (string.IsNullOrWhiteSpace(s.Engine.LastError) ? "加载模型后自动启动" : s.Engine.LastError);
        ModelValue.Text = s.Selected?.DisplayName ?? "未选择";
        ModelMeta.Text = s.Selected?.MetaText ?? "在「模型」页添加 GGUF";
        ClusterValue.Text = $"{s.Cluster.RoleText} · 远程 {(s.Remote.Active is null ? "未共享" : "共享中")}";
        ClusterMeta.Text = s.Cluster.Peers.Count > 0
            ? $"{s.Cluster.Peers.Count} 台在线设备"
            : (string.IsNullOrWhiteSpace(s.Cluster.Message) ? "在「集群」页创建或加入协同组" : s.Cluster.Message);

        var models = s.Models;
        if (ModelCombo.ItemsSource is not List<ModelInfo> || ((List<ModelInfo>)ModelCombo.ItemsSource).Count != models.Count)
            ModelCombo.ItemsSource = models;
        if (s.Selected is not null)
        {
            var match = models.FirstOrDefault(m => m.Id == s.Selected.Id);
            if (match is not null && !ReferenceEquals(ModelCombo.SelectedItem, match)) ModelCombo.SelectedItem = match;
        }
        LoadButton.IsEnabled = ModelCombo.SelectedItem is ModelInfo && !s.Engine.Running;

        var recent = new StringBuilder();
        RecentModels.ItemsSource = models.Take(6).Select(m => new Border
        {
            Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(Windows.UI.Color.FromArgb(40, 47, 107, 255)),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(12, 8, 12, 8),
            Margin = new Thickness(0, 0, 0, 6),
            Child = new StackPanel
            {
                Spacing = 2,
                Children =
                {
                    new TextBlock { Text = m.DisplayName, FontSize = 13, TextTrimming = TextTrimming.CharacterEllipsis,
                        Foreground = (Microsoft.UI.Xaml.Media.Brush)Application.Current.Resources["AppTextPrimaryBrush"] },
                    new TextBlock { Text = m.MetaText, FontSize = 11,
                        Foreground = (Microsoft.UI.Xaml.Media.Brush)Application.Current.Resources["AppTextSecondaryBrush"] },
                },
            },
        }).ToList();
        if (models.Count == 0)
            RecentModels.ItemsSource = new List<TextBlock> { new() { Text = "还没有模型，去「模型」页添加", FontSize = 12 } };

        SystemText.Text = $"CPU {s.System.Cpu} 核 · 内存 {Models.JsonHelp.FmtSize(s.System.MemTotal)}（可用 {Models.JsonHelp.FmtSize(s.System.MemFree)}）\n{s.System.Os}";
        PathsText.Text = $"模型目录  {s.CfgStr("model_dir")}\n引擎       {s.CfgStr("engine_path")}\nWeb 端口  {s.CfgInt("web_port")} · 引擎端口 {s.CfgInt("engine_api_port")}";
    }

    private async void LoadButton_Click(object sender, RoutedEventArgs e)
    {
        if (ModelCombo.SelectedItem is not ModelInfo m) return;
        BusyBar.Visibility = Visibility.Visible;
        ActionMessage.Text = "正在加载 " + m.DisplayName + " …（大模型流式加载可能需要几秒）";
        try
        {
            await Shell.Client.PostJsonAsync("api/models/select", new { id = m.Id });
            await Shell.Client.PostJsonAsync("api/engine/load", new { id = m.Id });
            ActionMessage.Text = "模型已加载";
            await RefreshAsync();
        }
        catch (Exception ex) { ActionMessage.Text = "加载失败：" + ex.Message; }
        finally { BusyBar.Visibility = Visibility.Collapsed; }
    }

    private async void UnloadButton_Click(object sender, RoutedEventArgs e)
    {
        try { await Shell.Client.PostJsonAsync("api/engine/unload"); ActionMessage.Text = "引擎已卸载"; await RefreshAsync(); }
        catch (Exception ex) { ActionMessage.Text = "卸载失败：" + ex.Message; }
    }

    private void ChatButton_Click(object sender, RoutedEventArgs e) => Shell.Navigate("chat");
    private async void RefreshButton_Click(object sender, RoutedEventArgs e) => await RefreshAsync();
}
