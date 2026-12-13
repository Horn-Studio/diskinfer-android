using System.Diagnostics;
using System.Net.Http;
using System.Text.Json;
using System.Text.Json.Nodes;
using Diskinfer.Models;

namespace Diskinfer.Services;

/// <summary>
/// Starts (or attaches to) the Python backend that owns the engine, cluster,
/// remote-sharing and market logic. The WinUI shell only talks HTTP to it.
/// </summary>
public sealed class BackendHost
{
    public string RootDir { get; private set; } = "";
    public string BaseUrl { get; private set; } = "";
    public int Port { get; private set; }
    public bool OwnsProcess => _process is { HasExited: false };
    public string PythonPath { get; private set; } = "";
    public string LastOutput { get; private set; } = "";

    private Process? _process;
    private readonly List<string> _output = new();
    private readonly object _lock = new();

    public static string? FindRoot()
    {
        var env = Environment.GetEnvironmentVariable("DISKINFER_WIN_ROOT");
        if (!string.IsNullOrWhiteSpace(env) && File.Exists(Path.Combine(env, "launcher.py"))) return env;
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        for (int i = 0; i < 10 && dir is not null; i++, dir = dir.Parent)
        {
            if (File.Exists(Path.Combine(dir.FullName, "launcher.py")) &&
                Directory.Exists(Path.Combine(dir.FullName, "app")))
                return dir.FullName;
        }
        return null;
    }

    public static string? FindPython(string rootDir = "")
    {
        var env = Environment.GetEnvironmentVariable("DISKINFER_PYTHON");
        if (!string.IsNullOrWhiteSpace(env) && File.Exists(env)) return env;
        // bundled embeddable Python shipped with the Windows release
        foreach (var candidate in new[]
                 {
                     Path.Combine(rootDir, "runtime", "python", "python.exe"),
                     Path.Combine(AppContext.BaseDirectory, "runtime", "python", "python.exe"),
                     Path.Combine(rootDir, "python", "python.exe"),
                 })
            if (File.Exists(candidate)) return candidate;
        foreach (var name in new[] { "python.exe", "python3.exe", "python" })
        {
            var path = FindOnPath(name);
            if (path is not null) return path;
        }
        // common install locations
        foreach (var candidate in new[]
                 {
                     Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "Python"),
                 })
        {
            if (!Directory.Exists(candidate)) continue;
            foreach (var exe in Directory.EnumerateFiles(candidate, "python.exe", SearchOption.AllDirectories).Take(1))
                return exe;
        }
        return null;
    }

    private static string? FindOnPath(string name)
    {
        var paths = (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator);
        foreach (var p in paths)
        {
            if (string.IsNullOrWhiteSpace(p)) continue;
            try
            {
                var full = Path.Combine(p.Trim('"'), name);
                if (File.Exists(full)) return full;
            }
            catch (Exception) { }
        }
        return null;
    }

    private int ReadConfiguredPort(string root)
    {
        try
        {
            var cfgPath = Path.Combine(root, "config.json");
            if (File.Exists(cfgPath))
            {
                var node = JsonNode.Parse(File.ReadAllText(cfgPath));
                if (node?["web_port"] is JsonValue v && v.TryGetValue<int>(out var port) && port > 0)
                    return port;
            }
        }
        catch (Exception) { }
        return 8765;
    }

    public async Task<(bool ok, string message)> EnsureStartedAsync(IProgress<string>? progress = null, CancellationToken ct = default)
    {
        var root = FindRoot();
        if (root is null)
        {
            return (false, "找不到 Diskinfer Python 后端目录（launcher.py / app）。\n可以把 winui 目录和 windows-app 放在同一目录，或设置环境变量 DISKINFER_WIN_ROOT。");
        }
        RootDir = root;
        Port = ReadConfiguredPort(root);
        BaseUrl = $"http://127.0.0.1:{Port}";
        progress?.Report($"连接本地后端 {BaseUrl} …");
        if (await HealthAsync(ct).ConfigureAwait(false))
        {
            progress?.Report("已连接到正在运行的后端");
            return (true, "attached");
        }

        PythonPath = FindPython(RootDir) ?? "";
        if (PythonPath.Length == 0)
        {
            return (false, "找不到 Python 3。请安装 Python 3.10+ 并加入 PATH，或设置环境变量 DISKINFER_PYTHON 指向 python.exe。");
        }
        progress?.Report($"启动后端：{Path.GetFileName(PythonPath)} launcher.py --no-window --port {Port}");
        var psi = new ProcessStartInfo
        {
            FileName = PythonPath,
            WorkingDirectory = RootDir,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = System.Text.Encoding.UTF8,
            StandardErrorEncoding = System.Text.Encoding.UTF8,
        };
        psi.ArgumentList.Add("launcher.py");
        psi.ArgumentList.Add("--no-window");
        psi.ArgumentList.Add("--port");
        psi.ArgumentList.Add(Port.ToString());
        try
        {
            _process = Process.Start(psi);
        }
        catch (Exception ex)
        {
            return (false, "启动 Python 后端失败：" + ex.Message);
        }
        if (_process is null) return (false, "启动 Python 后端失败");
        _process.OutputDataReceived += (_, e) => Append(e.Data);
        _process.ErrorDataReceived += (_, e) => Append(e.Data);
        _process.BeginOutputReadLine();
        _process.BeginErrorReadLine();

        var deadline = DateTime.UtcNow.AddSeconds(30);
        while (DateTime.UtcNow < deadline)
        {
            ct.ThrowIfCancellationRequested();
            if (_process.HasExited)
                return (false, "后端进程提前退出。\n" + Tail());
            if (await HealthAsync(ct).ConfigureAwait(false))
            {
                progress?.Report("后端已就绪");
                return (true, "started");
            }
            await Task.Delay(400, ct).ConfigureAwait(false);
        }
        return (false, "等待后端启动超时。\n" + Tail());
    }

    private void Append(string? line)
    {
        if (string.IsNullOrWhiteSpace(line)) return;
        lock (_lock)
        {
            _output.Add(line);
            if (_output.Count > 400) _output.RemoveRange(0, _output.Count - 400);
            LastOutput = string.Join("\n", _output);
        }
    }

    public string Tail()
    {
        lock (_lock) return string.Join("\n", _output.TakeLast(30));
    }

    private async Task<bool> HealthAsync(CancellationToken ct)
    {
        try
        {
            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(2) };
            using var resp = await http.GetAsync(BaseUrl + "/health", ct).ConfigureAwait(false);
            return resp.IsSuccessStatusCode;
        }
        catch (Exception) { return false; }
    }

    public int ProcessId
    {
        get
        {
            try { return _process is { HasExited: false } p ? p.Id : 0; }
            catch (Exception) { return 0; }
        }
    }

    public async Task<(bool ok, string message)> RestartAsync(IProgress<string>? progress = null, CancellationToken ct = default)
    {
        StopIfOwned();
        await Task.Delay(600, ct).ConfigureAwait(false);
        return await EnsureStartedAsync(progress, ct).ConfigureAwait(false);
    }

    public void StopIfOwned()
    {
        var p = _process;
        _process = null;
        if (p is null) return;
        try
        {
            if (!p.HasExited)
            {
                p.Kill(entireProcessTree: true);
                p.WaitForExit(3000);
            }
        }
        catch (Exception) { }
        finally { p.Dispose(); }
    }
}
