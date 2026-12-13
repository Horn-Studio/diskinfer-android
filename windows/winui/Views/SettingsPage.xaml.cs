using Diskinfer.Models;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage.Pickers;

namespace Diskinfer.Views;

public sealed partial class SettingsPage : Page
{
    private MainWindow Shell => App.Shell!;
    private StateSnapshot? _state;

    public SettingsPage()
    {
        InitializeComponent();
        Loaded += (_, _) => _ = LoadAsync();
    }

    private async Task LoadAsync()
    {
        try
        {
            var s = await Shell.Client.GetStateAsync();
            _state = s;
            ModelDirBox.Text = s.CfgStr("model_dir") ?? "";
            EnginePathBox.Text = s.CfgStr("engine_path") ?? "";
            ContextBox.Value = s.CfgInt("context", 2048);
            UbatchBox.Value = s.CfgInt("ubatch", 128);
            ThreadsBox.Value = s.CfgInt("threads", 8);
            ArenaBox.Value = s.CfgInt("arena_mb", 0);
            MaxTokensBox.Value = s.CfgInt("max_tokens", 512);
            ApiPortBox.Value = s.CfgInt("engine_api_port", 18080);
            WebPortBox.Value = s.CfgInt("web_port", 8765);
            RemotePortBox.Value = s.CfgInt("remote_port", 8765);
            SystemPromptBox.Text = s.CfgStr("system_prompt") ?? "";
            ApiEnabledCheck.IsChecked = s.CfgBool("api_enabled");
            ApiLanCheck.IsChecked = s.CfgBool("api_lan");
            GatewayCheck.IsChecked = s.CfgBool("gateway_enabled");
            ConfigPathText.Text = "配置文件：" + (s.CfgStr("config_path") ?? "");
            SaveMessage.Text = "";
        }
        catch (Exception ex) { SaveMessage.Text = "读取设置失败：" + ex.Message; }
    }

    private async void Reload_Click(object sender, RoutedEventArgs e) => await LoadAsync();

    private async void Save_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            await Shell.Client.PostJsonAsync("api/config", new
            {
                model_dir = ModelDirBox.Text?.Trim() ?? "",
                engine_path = EnginePathBox.Text?.Trim() ?? "",
                context = (int)ContextBox.Value,
                ubatch = (int)UbatchBox.Value,
                threads = (int)ThreadsBox.Value,
                arena_mb = (int)ArenaBox.Value,
                max_tokens = (int)MaxTokensBox.Value,
                engine_api_port = (int)ApiPortBox.Value,
                web_port = (int)WebPortBox.Value,
                remote_port = (int)RemotePortBox.Value,
                system_prompt = SystemPromptBox.Text ?? "",
                api_enabled = ApiEnabledCheck.IsChecked == true,
                api_lan = ApiLanCheck.IsChecked == true,
                gateway_enabled = GatewayCheck.IsChecked == true,
            });
            SaveMessage.Text = "设置已保存（部分设置下次加载模型/重启后端生效）";
            await LoadAsync();
            SaveMessage.Text = "设置已保存";
        }
        catch (Exception ex) { SaveMessage.Text = "保存失败：" + ex.Message; }
    }

    private async void BrowseModelDir_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var picker = new FolderPicker { SuggestedStartLocation = PickerLocationId.DocumentsLibrary };
            picker.FileTypeFilter.Add("*");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(Shell));
            var folder = await picker.PickSingleFolderAsync();
            if (folder is not null) ModelDirBox.Text = folder.Path;
        }
        catch (Exception ex) { SaveMessage.Text = "选择目录失败：" + ex.Message; }
    }

    private async void BrowseEngine_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var picker = new FileOpenPicker { SuggestedStartLocation = PickerLocationId.ComputerFolder };
            picker.FileTypeFilter.Add(".exe");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(Shell));
            var file = await picker.PickSingleFileAsync();
            if (file is not null) EnginePathBox.Text = file.Path;
        }
        catch (Exception ex) { SaveMessage.Text = "选择引擎失败：" + ex.Message; }
    }
}
