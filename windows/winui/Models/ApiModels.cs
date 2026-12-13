using System.Globalization;
using System.Text.Json;

namespace Diskinfer.Models;

public static class JsonHelp
{
    public static string Str(this JsonElement e, string name, string fallback = "")
        => e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String
            ? (v.GetString() ?? fallback) : fallback;

    public static int Int(this JsonElement e, string name, int fallback = 0)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var v)) return fallback;
        if (v.ValueKind == JsonValueKind.Number) return v.TryGetInt32(out var i) ? i : fallback;
        if (v.ValueKind == JsonValueKind.String && int.TryParse(v.GetString(), out var s)) return s;
        return fallback;
    }

    public static long Long(this JsonElement e, string name, long fallback = 0)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var v)) return fallback;
        if (v.ValueKind == JsonValueKind.Number) return v.TryGetInt64(out var i) ? i : fallback;
        if (v.ValueKind == JsonValueKind.String && long.TryParse(v.GetString(), out var s)) return s;
        return fallback;
    }

    public static double Dbl(this JsonElement e, string name, double fallback = 0)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var v)) return fallback;
        if (v.ValueKind == JsonValueKind.Number) return v.TryGetDouble(out var d) ? d : fallback;
        if (v.ValueKind == JsonValueKind.String && double.TryParse(v.GetString(), NumberStyles.Float, CultureInfo.InvariantCulture, out var s)) return s;
        return fallback;
    }

    public static bool Bool(this JsonElement e, string name, bool fallback = false)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var v)) return fallback;
        if (v.ValueKind == JsonValueKind.True) return true;
        if (v.ValueKind == JsonValueKind.False) return false;
        if (v.ValueKind == JsonValueKind.Number) return v.TryGetInt32(out var i) && i != 0;
        if (v.ValueKind == JsonValueKind.String && bool.TryParse(v.GetString(), out var b)) return b;
        return fallback;
    }

    public static List<JsonElement> Arr(this JsonElement e, string name)
    {
        var list = new List<JsonElement>();
        if (e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in v.EnumerateArray()) list.Add(item.Clone());
        }
        return list;
    }

    public static JsonElement? Obj(this JsonElement e, string name)
        => e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Object
            ? v.Clone() : null;

    public static string FmtSize(long bytes)
    {
        if (bytes <= 0) return "—";
        string[] units = { "B", "KiB", "MiB", "GiB", "TiB" };
        double v = bytes; int u = 0;
        while (v >= 1024 && u < units.Length - 1) { v /= 1024; u++; }
        return $"{v:0.##} {units[u]}";
    }
}

public sealed class ModelInfo
{
    public string Id { get; init; } = "";
    public string Path { get; init; } = "";
    public string Name { get; init; } = "";
    public string File { get; init; } = "";
    public long Size { get; init; }
    public string Arch { get; init; } = "";
    public int Layers { get; init; }
    public long Context { get; init; }
    public long Params { get; init; }
    public int Tensors { get; init; }

    public string DisplayName => string.IsNullOrWhiteSpace(Name) ? File : Name;
    public string SizeText => JsonHelp.FmtSize(Size);
    public string MetaText => $"{Arch}{(Layers > 0 ? " · " + Layers + " 层" : "")} · {SizeText}";

    public static ModelInfo Parse(JsonElement e) => new()
    {
        Id = e.Str("id"),
        Path = e.Str("path"),
        Name = e.Str("name"),
        File = e.Str("file"),
        Size = e.Long("size"),
        Arch = e.Str("arch"),
        Layers = e.Int("layers"),
        Context = e.Long("context"),
        Params = e.Long("params"),
        Tensors = e.Int("tensors"),
    };
}

public sealed class EngineInfo
{
    public bool Running { get; init; }
    public int Port { get; init; }
    public string ModelName { get; init; } = "";
    public string LastError { get; init; } = "";
    public double LoadedAt { get; init; }
    public string StatusText => Running ? $"运行中 · {Port}" : "未启动";

    public static EngineInfo Parse(JsonElement e)
    {
        var model = e.Obj("model");
        string name = "";
        if (model is { } m) name = m.Str("name", m.Str("file", ""));
        return new EngineInfo
        {
            Running = e.Bool("running"),
            Port = e.Int("port"),
            ModelName = name,
            LastError = e.Str("last_error"),
            LoadedAt = e.Dbl("loaded_at"),
        };
    }
}

public sealed class PeerInfo
{
    public string Id { get; init; } = "";
    public string Name { get; init; } = "";
    public string Address { get; init; } = "";
    public int Port { get; init; }
    public int FreeMem { get; init; }
    public int Cores { get; init; }
    public double Load { get; init; }
    public bool Online { get; init; }
    public string MetaText => $"{Address} · {FreeMem} MiB · {Cores} 核 · 负载 {Load:0.00}";

    public static PeerInfo Parse(JsonElement e) => new()
    {
        Id = e.Str("id"), Name = e.Str("name"), Address = e.Str("address"),
        Port = e.Int("port"), FreeMem = e.Int("freeMem"), Cores = e.Int("cores"),
        Load = e.Dbl("load"), Online = e.Bool("online"),
    };
}

public sealed class ClusterInfo
{
    public string Role { get; init; } = "none";
    public bool Running { get; init; }
    public string Group { get; init; } = "";
    public string PairingCode { get; init; } = "";
    public int Port { get; init; }
    public string Message { get; init; } = "";
    public bool Monitor { get; init; }
    public double TransferProgress { get; init; }
    public string TransferMessage { get; init; } = "";
    public string TransferError { get; init; } = "";
    public int MasterSplit { get; init; }
    public int TotalLayers { get; init; }
    public List<PeerInfo> Peers { get; init; } = new();

    public bool PleEnabled { get; init; }
    public int PleIndex { get; init; }
    public int PleCount { get; init; }
    public int PleServePort { get; init; }
    public string PleMessage { get; init; } = "";
    public string PleError { get; init; } = "";
    public long PleLocalStart { get; init; }
    public long PleLocalEnd { get; init; }

    public string RoleText => Role switch { "master" => "主设备", "worker" => "副设备", _ => "未组网" };

    public static ClusterInfo Parse(JsonElement e) => new()
    {
        Role = e.Str("role", "none"), Running = e.Bool("running"), Group = e.Str("group"),
        PairingCode = e.Str("pairing_code"), Port = e.Int("port"), Message = e.Str("message"),
        Monitor = e.Bool("monitor"), TransferProgress = e.Dbl("transfer_progress"),
        TransferMessage = e.Str("transfer_message"), TransferError = e.Str("transfer_error"),
        MasterSplit = e.Int("master_split"), TotalLayers = e.Int("total_layers"),
        Peers = e.Arr("peers").Select(PeerInfo.Parse).ToList(),
        PleEnabled = e.Bool("ple_enabled"), PleIndex = e.Int("ple_index", -1),
        PleCount = e.Int("ple_count"), PleServePort = e.Int("ple_serve_port"),
        PleMessage = e.Str("ple_message"), PleError = e.Str("ple_error"),
        PleLocalStart = e.Long("ple_local_start"), PleLocalEnd = e.Long("ple_local_end"),
    };
}

public sealed class RemoteModelInfo
{
    public string Id { get; init; } = "";
    public string DisplayName { get; init; } = "";
    public string Arch { get; init; } = "";
    public long Size { get; init; }
    public int ShardCount { get; init; }
    public string State { get; init; } = "idle";
    public bool Missing { get; init; }

    public string MetaText => $"{Arch} · {JsonHelp.FmtSize(Size)} · {ShardCount} 片 · {(State == "serving" ? "共享中" : "空闲")}";

    public static RemoteModelInfo Parse(JsonElement e) => new()
    {
        Id = e.Str("id"), DisplayName = e.Str("display_name", e.Str("name")),
        Arch = e.Str("arch"), Size = e.Long("size"), ShardCount = e.Int("shard_count"),
        State = e.Str("state", "idle"), Missing = e.Bool("missing"),
    };
}

public sealed class RemoteInfo
{
    public List<RemoteModelInfo> Models { get; init; } = new();
    public int DefaultPort { get; init; }
    public string DefaultToken { get; init; } = "";
    public JsonElement? Active { get; init; }

    public static RemoteInfo Parse(JsonElement e) => new()
    {
        Models = e.Arr("models").Select(RemoteModelInfo.Parse).ToList(),
        DefaultPort = e.Int("default_port"), DefaultToken = e.Str("default_token"),
        Active = e.Obj("active"),
    };
}

public sealed class WorkerInfo
{
    public bool Running { get; init; }
    public int StartLayer { get; init; }
    public int EndLayer { get; init; }
    public string Error { get; init; } = "";
    public List<string> Logs { get; init; } = new();

    public static WorkerInfo Parse(JsonElement e) => new()
    {
        Running = e.Bool("running"), StartLayer = e.Int("start"), EndLayer = e.Int("end"),
        Error = e.Str("error"),
        Logs = e.Arr("logs").Select(x => x.ValueKind == JsonValueKind.String ? x.GetString() ?? "" : x.ToString()).ToList(),
    };
}

public sealed class SystemInfo
{
    public string Theme { get; init; } = "";
    public string Os { get; init; } = "";
    public int Cpu { get; init; }
    public long MemTotal { get; init; }
    public long MemFree { get; init; }

    public static SystemInfo Parse(JsonElement e) => new()
    {
        Theme = e.Str("theme"), Os = e.Str("os"),
        Cpu = e.Int("cpu_count"), MemTotal = e.Long("mem_total"), MemFree = e.Long("mem_free"),
    };
}

public sealed class StateSnapshot
{
    public bool Ok { get; init; }
    public string Error { get; init; } = "";
    public EngineInfo Engine { get; init; } = new();
    public ClusterInfo Cluster { get; init; } = new();
    public RemoteInfo Remote { get; init; } = new();
    public WorkerInfo Worker { get; init; } = new();
    public SystemInfo System { get; init; } = new();
    public ModelInfo? Selected { get; init; }
    public List<ModelInfo> Models { get; init; } = new();
    public Dictionary<string, JsonElement> Config { get; init; } = new();

    public string? CfgStr(string key) => Config.TryGetValue(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
    public int CfgInt(string key, int fallback = 0) => Config.TryGetValue(key, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetInt32(out var i) ? i : fallback;
    public bool CfgBool(string key, bool fallback = false) => Config.TryGetValue(key, out var v) && v.ValueKind is JsonValueKind.True or JsonValueKind.False ? v.GetBoolean() : fallback;

    public static StateSnapshot Parse(JsonElement root)
    {
        var cfg = new Dictionary<string, JsonElement>();
        if (root.Obj("config") is { } c)
            foreach (var p in c.EnumerateObject()) cfg[p.Name] = p.Value.Clone();
        var sel = root.Obj("selected");
        return new StateSnapshot
        {
            Ok = root.Bool("ok"),
            Engine = root.Obj("engine") is { } e ? EngineInfo.Parse(e) : new(),
            Cluster = root.Obj("cluster") is { } cl ? ClusterInfo.Parse(cl) : new(),
            Remote = root.Obj("remote") is { } r ? RemoteInfo.Parse(r) : new(),
            Worker = root.Obj("worker") is { } w ? WorkerInfo.Parse(w) : new(),
            System = root.Obj("system") is { } s ? SystemInfo.Parse(s) : new(),
            Selected = sel is { } sm ? ModelInfo.Parse(sm) : null,
            Models = root.Arr("models").Select(ModelInfo.Parse).ToList(),
            Config = cfg,
        };
    }
}

public sealed class ChatEvent
{
    public string Type { get; init; } = "";
    public string Text { get; init; } = "";
    public string Reasoning { get; init; } = "";
    public string Error { get; init; } = "";
    public string FinishReason { get; init; } = "";
}

public sealed class EngineLogLine
{
    public long Id { get; init; }
    public string Stream { get; init; } = "engine";
    public string Text { get; init; } = "";
    public double T { get; init; }
}
