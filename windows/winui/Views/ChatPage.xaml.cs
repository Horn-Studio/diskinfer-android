using System.Text;
using Diskinfer.Models;
using Diskinfer.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Windows.Globalization.NumberFormatting;
using Windows.System;

namespace Diskinfer.Views;

public sealed partial class ChatPage : Page
{
    private MainWindow Shell => App.Shell!;
    private readonly List<(string Role, string Text)> _history = new();
    private string _systemPrompt = "";
    private CancellationTokenSource? _cts;
    private TextBlock? _streamingText;
    private TextBlock? _streamingReasoning;

    public ChatPage()
    {
        InitializeComponent();
        ConfigureNumberBoxes();
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void ConfigureNumberBoxes()
    {
        // WinUI NumberBox otherwise shows raw float/double tails such as
        // 0.6999999881 for 0.7 when the value comes from JSON.
        var twoDigits = new DecimalFormatter
        {
            IntegerDigits = 1,
            FractionDigits = 2,
            NumberRounder = new IncrementNumberRounder
            {
                Increment = 0.01,
                RoundingAlgorithm = RoundingAlgorithm.RoundHalfAwayFromZero,
            },
        };
        TempBox.NumberFormatter = twoDigits;
        TopPBox.NumberFormatter = twoDigits;
        TopKBox.NumberFormatter = new DecimalFormatter { IntegerDigits = 1, FractionDigits = 0 };
        MaxTokensBox.NumberFormatter = new DecimalFormatter { IntegerDigits = 1, FractionDigits = 0 };
    }

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
        try
        {
            var s = await Shell.Client.GetStateAsync();
            ChatEngineStatus.Text = s.Engine.Running
                ? $"引擎运行中 · 端口 {s.Engine.Port} · {(string.IsNullOrWhiteSpace(s.Engine.ModelName) ? "模型已加载" : s.Engine.ModelName)}"
                : "引擎未启动（请先在首页加载模型）";
            if (string.IsNullOrEmpty(_systemPrompt)) _systemPrompt = s.CfgStr("system_prompt") ?? "";
            if (string.IsNullOrEmpty(SystemPromptBox.Text)) SystemPromptBox.Text = _systemPrompt;
            if (TempBox.Value == 0.7 && s.Config.TryGetValue("temperature", out var t) && t.ValueKind == System.Text.Json.JsonValueKind.Number)
                TempBox.Value = t.GetDouble();
            if (MaxTokensBox.Value == 512 && s.Config.TryGetValue("max_tokens", out var mt) && mt.ValueKind == System.Text.Json.JsonValueKind.Number)
                MaxTokensBox.Value = mt.GetInt32();
        }
        catch (Exception ex) { ChatError.Text = ex.Message; }
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        _cts?.Cancel();
    }

    private void ApplySystemPrompt_Click(object sender, RoutedEventArgs e)
    {
        _systemPrompt = SystemPromptBox.Text?.Trim() ?? "";
    }

    private void InputBox_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter && (Microsoft.UI.Input.InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control) &
            Windows.UI.Core.CoreVirtualKeyStates.Down) == Windows.UI.Core.CoreVirtualKeyStates.Down)
        {
            e.Handled = true;
            _ = SendAsync();
        }
    }

    private async void SendButton_Click(object sender, RoutedEventArgs e) => await SendAsync();

    private async Task SendAsync()
    {
        var prompt = InputBox.Text?.Trim() ?? "";
        if (prompt.Length == 0) return;
        if (_streamingText is not null) return;
        ChatError.Text = "";
        InputBox.Text = "";
        AddMessage("你", prompt, false);
        _history.Add(("user", prompt));
        _streamingText = AddMessage("Diskinfer", "", true);
        _streamingReasoning = null;
        SendButton.IsEnabled = false;
        StopButton.IsEnabled = true;
        _cts = new CancellationTokenSource();
        var builder = new StringBuilder();
        var reasoningBuilder = new StringBuilder();
        try
        {
            var messages = new List<object>();
            if (_systemPrompt.Length > 0) messages.Add(new { role = "system", content = _systemPrompt });
            foreach (var (role, text) in _history) messages.Add(new { role, content = text });
            var settings = new Dictionary<string, object?>
            {
                ["temperature"] = (double)TempBox.Value,
                ["top_p"] = (double)TopPBox.Value,
                ["top_k"] = (int)TopKBox.Value,
                ["max_tokens"] = (int)MaxTokensBox.Value,
            };
            await foreach (var evt in Shell.Client.ChatStreamAsync(messages, settings, _cts.Token))
            {
                if (evt.Type == "delta")
                {
                    if (!string.IsNullOrEmpty(evt.Reasoning))
                    {
                        if (_streamingReasoning is null)
                            _streamingReasoning = AddReasoningBlock();
                        reasoningBuilder.Append(evt.Reasoning);
                        _streamingReasoning.Text = reasoningBuilder.ToString();
                    }
                    if (!string.IsNullOrEmpty(evt.Text))
                    {
                        builder.Append(evt.Text);
                        if (_streamingText is not null)
                        {
                            _streamingText.Text = builder.ToString();
                            ScrollToBottom();
                        }
                    }
                }
                else if (evt.Type == "error")
                {
                    ChatError.Text = evt.Error;
                }
            }
            var answer = builder.ToString();
            if (answer.Length > 0) _history.Add(("assistant", answer));
        }
        catch (OperationCanceledException) { ChatError.Text = "已停止生成"; }
        catch (Exception ex) { ChatError.Text = "生成失败：" + ex.Message; }
        finally
        {
            _streamingText = null;
            _streamingReasoning = null;
            SendButton.IsEnabled = true;
            StopButton.IsEnabled = false;
            _cts?.Dispose();
            _cts = null;
            if (builder.Length > 0) ScrollToBottom();
        }
    }

    private TextBlock AddMessage(string role, string text, bool streaming)
    {
        var isUser = role == "你";
        var title = new TextBlock
        {
            Text = role,
            FontSize = 11,
            Foreground = (Brush)Application.Current.Resources[isUser ? "AppAccentBrush" : "AppTextMutedBrush"],
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        };
        var body = new TextBlock
        {
            Text = text,
            TextWrapping = TextWrapping.Wrap,
            IsTextSelectionEnabled = true,
            FontSize = 14,
            Foreground = (Brush)Application.Current.Resources["AppTextPrimaryBrush"],
        };
        var panel = new StackPanel { Spacing = 4, Children = { title, body } };
        var border = new Border
        {
            Background = new SolidColorBrush(isUser
                ? Windows.UI.Color.FromArgb(50, 47, 107, 255)
                : Windows.UI.Color.FromArgb(70, 13, 28, 60)),
            CornerRadius = new CornerRadius(12),
            Padding = new Thickness(14, 10, 14, 10),
            Child = panel,
            HorizontalAlignment = isUser ? HorizontalAlignment.Right : HorizontalAlignment.Stretch,
            MaxWidth = 760,
        };
        MessagesPanel.Children.Add(border);
        ScrollToBottom();
        return body;
    }

    private TextBlock AddReasoningBlock()
    {
        var tb = new TextBlock
        {
            TextWrapping = TextWrapping.Wrap,
            FontSize = 12,
            FontStyle = Windows.UI.Text.FontStyle.Italic,
            Foreground = (Brush)Application.Current.Resources["AppTextSecondaryBrush"],
            IsTextSelectionEnabled = true,
        };
        MessagesPanel.Children.Add(new Border
        {
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(40, 120, 140, 190)),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(12, 8, 12, 8),
            Child = new StackPanel { Spacing = 3, Children = { new TextBlock { Text = "思考过程", FontSize = 10 }, tb } },
        });
        return tb;
    }

    private void ScrollToBottom()
    {
        DispatcherQueue.TryEnqueue(() => ChatScroll.ChangeView(null, ChatScroll.ScrollableHeight, null, true));
    }

    private void StopButton_Click(object sender, RoutedEventArgs e) => _cts?.Cancel();

    private void ClearButton_Click(object sender, RoutedEventArgs e)
    {
        _cts?.Cancel();
        _history.Clear();
        MessagesPanel.Children.Clear();
        ChatError.Text = "";
    }
}
