using System.IO;
using System.Text;
using System.Text.Json;
using Diskinfer.Models;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using Windows.Storage.Streams;
using Windows.Storage.Pickers;

namespace Diskinfer.Views;

public sealed partial class RemotePage : Page
{
    private MainWindow Shell => App.Shell!;
    private RemoteInfo _remote = new();
    private string _activeBase = "";

    public RemotePage()
    {
        InitializeComponent();
        Loaded += (_, _) => _ = RefreshAsync();
    }

    private async Task RefreshAsync()
    {
        try
        {
            var s = await Shell.Client.GetStateAsync();
            _remote = s.Remote;
            RemoteList.ItemsSource = _remote.Models;
            if (PortBox.Value <= 0) PortBox.Value = _remote.DefaultPort > 0 ? _remote.DefaultPort : 8765;
            if (string.IsNullOrEmpty(TokenBox.Text)) TokenBox.Text = _remote.DefaultToken;
            var active = s.Remote.Active;
            if (active is { } a)
            {
                _activeBase = a.Str("base_url", a.Str("base"));
                var sb = new StringBuilder();
                sb.AppendLine("共享中：" + a.Str("display_name", a.Str("name")));
                sb.AppendLine("地址：" + _activeBase);
                if (!string.IsNullOrWhiteSpace(a.Str("token"))) sb.AppendLine("口令：" + a.Str("token"));
                foreach (var shard in a.Arr("shards"))
                    sb.AppendLine($"  分片 {shard.Int("index")}  {JsonHelp.FmtSize(shard.Long("size"))}");
                ActiveText.Text = sb.ToString().TrimEnd();
                await UpdateQrAsync(_activeBase);
            }
            else
            {
                _activeBase = "";
                ActiveText.Text = "当前没有共享中的模型";
                QrPanel.Visibility = Visibility.Collapsed;
                QrImage.Source = null;
            }
        }
        catch (Exception ex) { RemoteMessage.Text = "读取失败：" + ex.Message; }
    }

    private void RemoteList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (RemoteList.SelectedItem is RemoteModelInfo m)
        {
            if (PortBox.Value <= 0) PortBox.Value = _remote.DefaultPort > 0 ? _remote.DefaultPort : 8765;
            ActionMessage.Text = "已选择：" + m.DisplayName;
        }
    }

    private async void Refresh_Click(object sender, RoutedEventArgs e) => await RefreshAsync();

    private async void Add_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var picker = new FileOpenPicker { SuggestedStartLocation = PickerLocationId.Downloads };
            picker.FileTypeFilter.Add(".gguf");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(Shell));
            var files = await picker.PickMultipleFilesAsync();
            if (files is null || files.Count == 0) return;
            await Shell.Client.PostJsonAsync("api/remote/add", new { paths = files.Select(f => f.Path).ToArray() });
            RemoteMessage.Text = $"已添加 {files.Count} 个文件到共享列表";
            await RefreshAsync();
        }
        catch (Exception ex) { RemoteMessage.Text = "添加失败：" + ex.Message; }
    }

    private async void Start_Click(object sender, RoutedEventArgs e)
    {
        if (RemoteList.SelectedItem is not RemoteModelInfo m) { RemoteMessage.Text = "请先选择要共享的模型"; return; }
        ActionMessage.Text = "正在启动共享…";
        try
        {
            await Shell.Client.PostJsonAsync("api/remote/start", new
            {
                id = m.Id,
                port = (int)PortBox.Value,
                token = TokenBox.Text?.Trim() ?? "",
            });
            ActionMessage.Text = "共享已启动";
            await RefreshAsync();
        }
        catch (Exception ex) { ActionMessage.Text = "启动失败：" + ex.Message; }
    }

    private async void Stop_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            await Shell.Client.PostJsonAsync("api/remote/stop", new { id = (RemoteList.SelectedItem as RemoteModelInfo)?.Id ?? "" });
            ActionMessage.Text = "已停止共享";
            await RefreshAsync();
        }
        catch (Exception ex) { ActionMessage.Text = "停止失败：" + ex.Message; }
    }

    private async void Split_Click(object sender, RoutedEventArgs e)
    {
        if (RemoteList.SelectedItem is not RemoteModelInfo m) { RemoteMessage.Text = "请先选择模型"; return; }
        try
        {
            await Shell.Client.PostJsonAsync("api/remote/split", new { id = m.Id, shard_mb = (int)ShardBox.Value });
            RemoteMessage.Text = "拆分完成";
            await RefreshAsync();
        }
        catch (Exception ex) { RemoteMessage.Text = "拆分失败：" + ex.Message; }
    }

    private async void Remove_Click(object sender, RoutedEventArgs e)
    {
        if (RemoteList.SelectedItem is not RemoteModelInfo m) return;
        try { await Shell.Client.PostJsonAsync("api/remote/remove", new { id = m.Id }); RemoteMessage.Text = "已移除"; await RefreshAsync(); }
        catch (Exception ex) { RemoteMessage.Text = "移除失败：" + ex.Message; }
    }

    private async Task UpdateQrAsync(string baseUrl)
    {
        try
        {
            var bytes = await Shell.Client.GetBytesAsync(
                "api/remote/qr.png?scale=8&border=2&data=" + Uri.EscapeDataString(baseUrl));
            var bitmap = new BitmapImage();
            using var stream = new MemoryStream(bytes);
            await bitmap.SetSourceAsync(stream.AsRandomAccessStream());
            QrImage.Source = bitmap;
            QrPanel.Visibility = Visibility.Visible;
        }
        catch (Exception)
        {
            QrPanel.Visibility = Visibility.Collapsed;
        }
    }

    private void CopyAddress_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrWhiteSpace(_activeBase)) { RemoteMessage.Text = "没有共享中的地址"; return; }
        Ui.Copy(_activeBase);
        RemoteMessage.Text = "已复制地址";
    }

    private void CopyHint_Click(object sender, RoutedEventArgs e)
    {
        Ui.Copy($"手机端 DiscInfer：添加模型 → 从 DiscInfer 桌面端获取 → 输入电脑局域网 IP:{PortBox.Value}" +
                (string.IsNullOrWhiteSpace(TokenBox.Text) ? "" : $"（口令 {TokenBox.Text}）"));
        RemoteMessage.Text = "已复制连接说明";
    }
}

