using Diskinfer.Models;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage.Pickers;

namespace Diskinfer.Views;

public sealed partial class ModelsPage : Page
{
    private MainWindow Shell => App.Shell!;
    private List<ModelInfo> _models = new();
    private ModelInfo? _selected;

    public ModelsPage()
    {
        InitializeComponent();
        Loaded += (_, _) => _ = RefreshAsync();
    }

    private async Task RefreshAsync()
    {
        try
        {
            var s = await Shell.Client.GetStateAsync();
            _models = s.Models;
            ApplyFilter();
            ModelCountText.Text = $"{_models.Count} 个模型 · 当前 {s.Selected?.DisplayName ?? "未选择"}";
            if (s.Selected is not null)
            {
                _selected = _models.FirstOrDefault(m => m.Id == s.Selected.Id);
                ModelList.SelectedItem = _selected;
                ShowDetail(_selected);
            }
        }
        catch (Exception ex) { ModelMessage.Text = "读取失败：" + ex.Message; }
    }

    private void ApplyFilter()
    {
        var q = FilterBox.Text?.Trim() ?? "";
        var list = q.Length == 0
            ? _models
            : _models.Where(m => m.DisplayName.Contains(q, StringComparison.OrdinalIgnoreCase) ||
                                 m.Path.Contains(q, StringComparison.OrdinalIgnoreCase)).ToList();
        ModelList.ItemsSource = list;
    }

    private void FilterBox_TextChanged(object sender, TextChangedEventArgs e) => ApplyFilter();

    private void ModelList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (ModelList.SelectedItem is ModelInfo m) ShowDetail(m);
    }

    private void ModelList_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is ModelInfo m) ShowDetail(m);
    }

    private void ShowDetail(ModelInfo? m)
    {
        _selected = m;
        DetailName.Text = m?.DisplayName ?? "未选择";
        DetailMeta.Text = m is null ? "" : $"{m.MetaText}\n上下文 {m.Context} · tensors {m.Tensors}";
        DetailPath.Text = m?.Path ?? "";
        SelectButton.IsEnabled = m is not null;
        LoadButton.IsEnabled = m is not null;
        DeleteButton.IsEnabled = m is not null;
    }

    private async void Scan_Click(object sender, RoutedEventArgs e)
    {
        try { await Shell.Client.PostJsonAsync("api/models/scan"); ModelMessage.Text = "扫描完成"; await RefreshAsync(); }
        catch (Exception ex) { ModelMessage.Text = "扫描失败：" + ex.Message; }
    }

    private async void Import_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var picker = new FileOpenPicker { SuggestedStartLocation = PickerLocationId.Downloads };
            picker.FileTypeFilter.Add(".gguf");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(Shell));
            var files = await picker.PickMultipleFilesAsync();
            if (files is null || files.Count == 0) return;
            foreach (var f in files)
            {
                try { await Shell.Client.PostJsonAsync("api/models/import", new { path = f.Path }); }
                catch (Exception ex) { ModelMessage.Text = $"导入 {f.Name} 失败：{ex.Message}"; }
            }
            ModelMessage.Text = $"已导入 {files.Count} 个文件";
            await RefreshAsync();
        }
        catch (Exception ex) { ModelMessage.Text = "导入失败：" + ex.Message; }
    }

    private async void OpenDir_Click(object sender, RoutedEventArgs e)
    {
        try { await Shell.Client.PostJsonAsync("api/models/open-dir"); }
        catch (Exception ex) { ModelMessage.Text = "打开目录失败：" + ex.Message; }
    }

    private async void Select_Click(object sender, RoutedEventArgs e)
    {
        if (_selected is null) return;
        try { await Shell.Client.PostJsonAsync("api/models/select", new { id = _selected.Id }); ModelMessage.Text = "已设为当前模型"; await RefreshAsync(); }
        catch (Exception ex) { ModelMessage.Text = "设置失败：" + ex.Message; }
    }

    private async void Load_Click(object sender, RoutedEventArgs e)
    {
        if (_selected is null) return;
        try
        {
            ModelMessage.Text = "正在加载…";
            await Shell.Client.PostJsonAsync("api/models/select", new { id = _selected.Id });
            await Shell.Client.PostJsonAsync("api/engine/load", new { id = _selected.Id });
            ModelMessage.Text = "模型已加载";
        }
        catch (Exception ex) { ModelMessage.Text = "加载失败：" + ex.Message; }
    }

    private async void Delete_Click(object sender, RoutedEventArgs e)
    {
        if (_selected is null) return;
        if (!await Ui.ConfirmAsync(XamlRoot, "删除模型", $"从模型库移除「{_selected.DisplayName}」？\n不会删除磁盘文件。")) return;
        try { await Shell.Client.PostJsonAsync("api/models/remove", new { id = _selected.Id }); ModelMessage.Text = "已移除"; await RefreshAsync(); }
        catch (Exception ex) { ModelMessage.Text = "删除失败：" + ex.Message; }
    }
}
