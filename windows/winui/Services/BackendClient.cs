using System.Diagnostics;
using System.Net.Http;
using System.Net.Http.Json;
using System.Text;
using System.Text.Json;
using Diskinfer.Models;

namespace Diskinfer.Services;

/// <summary>HTTP client for the local Diskinfer Python backend.</summary>
public sealed class BackendClient
{
    private readonly HttpClient _http;
    public string BaseUrl { get; }

    public BackendClient(string baseUrl)
    {
        BaseUrl = baseUrl.TrimEnd('/');
        _http = new HttpClient { BaseAddress = new Uri(BaseUrl + "/"), Timeout = TimeSpan.FromSeconds(30) };
        _http.DefaultRequestHeaders.TryAddWithoutValidation("Accept", "application/json");
    }

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
        NumberHandling = System.Text.Json.Serialization.JsonNumberHandling.AllowReadingFromString,
    };

    public async Task<JsonElement> GetJsonAsync(string path, CancellationToken ct = default)
    {
        using var resp = await _http.GetAsync(path, ct).ConfigureAwait(false);
        var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode) throw new BackendException(ExtractError(text) ?? $"HTTP {(int)resp.StatusCode}");
        using var doc = JsonDocument.Parse(text);
        return doc.RootElement.Clone();
    }

    public async Task<JsonElement> PostJsonAsync(string path, object? body = null, CancellationToken ct = default)
    {
        var content = new StringContent(body is null ? "{}" : JsonSerializer.Serialize(body, JsonOptions), Encoding.UTF8, "application/json");
        using var resp = await _http.PostAsync(path, content, ct).ConfigureAwait(false);
        var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode) throw new BackendException(ExtractError(text) ?? $"HTTP {(int)resp.StatusCode}");
        using var doc = JsonDocument.Parse(text);
        return doc.RootElement.Clone();
    }

    public async Task<byte[]> GetBytesAsync(string path, CancellationToken ct = default)
    {
        using var resp = await _http.GetAsync(path, ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode) throw new BackendException($"HTTP {(int)resp.StatusCode}");
        return await resp.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false);
    }

    public async Task<StateSnapshot> GetStateAsync(CancellationToken ct = default)
    {
        var root = await GetJsonAsync("api/state", ct).ConfigureAwait(false);
        return StateSnapshot.Parse(root);
    }

    public async Task<StateSnapshot> GetModelsAsync(CancellationToken ct = default)
    {
        var root = await GetJsonAsync("api/models", ct).ConfigureAwait(false);
        var snap = new StateSnapshot
        {
            Ok = root.Bool("ok"),
            Models = root.Arr("models").Select(ModelInfo.Parse).ToList(),
        };
        if (root.Obj("selected") is { } sel) return new StateSnapshot
        {
            Ok = snap.Ok, Models = snap.Models, Selected = ModelInfo.Parse(sel),
        };
        return snap;
    }

    public async Task<List<EngineLogLine>> GetLogsAsync(long since, CancellationToken ct = default)
    {
        var root = await GetJsonAsync($"api/logs?since={since}", ct).ConfigureAwait(false);
        return root.Arr("logs").Select(e => new EngineLogLine
        {
            Id = e.Long("id"), Stream = e.Str("stream", "engine"), Text = e.Str("text"), T = e.Dbl("t"),
        }).ToList();
    }

    public async Task<JsonElement> GetWorkerLogsAsync(CancellationToken ct = default)
    {
        return await GetJsonAsync("api/worker/logs", ct).ConfigureAwait(false);
    }

    public async Task<JsonElement> GetRemoteModelsAsync(CancellationToken ct = default)
    {
        return await GetJsonAsync("api/remote/models", ct).ConfigureAwait(false);
    }

    /// <summary>POST /api/chat/stream and yield parsed SSE events.</summary>
    public async IAsyncEnumerable<ChatEvent> ChatStreamAsync(
        List<object> messages,
        Dictionary<string, object?> settings,
        [System.Runtime.CompilerServices.EnumeratorCancellation] CancellationToken ct = default)
    {
        var payload = new { messages, settings };
        using var req = new HttpRequestMessage(HttpMethod.Post, "api/chat/stream")
        {
            Content = new StringContent(JsonSerializer.Serialize(payload, JsonOptions), Encoding.UTF8, "application/json"),
        };
        using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
        {
            var err = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            throw new BackendException(ExtractError(err) ?? $"HTTP {(int)resp.StatusCode}");
        }
        await using var stream = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var reader = new StreamReader(stream, Encoding.UTF8);
        while (!reader.EndOfStream)
        {
            ct.ThrowIfCancellationRequested();
            var line = await reader.ReadLineAsync(ct).ConfigureAwait(false);
            if (line is null) break;
            if (!line.StartsWith("data:", StringComparison.Ordinal)) continue;
            var json = line[5..].Trim();
            if (json.Length == 0) continue;
            ChatEvent? evt = null;
            try
            {
                using var doc = JsonDocument.Parse(json);
                var e = doc.RootElement;
                evt = new ChatEvent
                {
                    Type = e.Str("type"),
                    Text = e.Str("text"),
                    Reasoning = e.Str("reasoning"),
                    Error = e.Str("error"),
                    FinishReason = e.Str("reason"),
                };
            }
            catch (JsonException) { }
            if (evt is not null) yield return evt;
        }
    }

    private static string? ExtractError(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        try
        {
            using var doc = JsonDocument.Parse(text);
            if (doc.RootElement.ValueKind == JsonValueKind.Object)
            {
                var err = doc.RootElement.Str("error");
                if (!string.IsNullOrWhiteSpace(err)) return err;
            }
        }
        catch (JsonException) { }
        return text.Length > 500 ? text[..500] : text;
    }
}

public sealed class BackendException : Exception
{
    public BackendException(string message) : base(message) { }
}
