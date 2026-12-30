using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Text;
using BepInEx.Logging;

namespace BepInEx.Unity.IL2CPP.Logging;

/// <summary>Private standalone diagnostics, independent of console and disk log settings.</summary>
internal sealed class AndroidCrashReport : ILogListener
{
    private const int ChunkBytes = 32 * 1024;
    private const int EntryChars = 8192;
    private static AndroidCrashReport current;

    private readonly string directory;
    private readonly object sync = new();
    private readonly Dictionary<Assembly, string> assemblies = new();
    private readonly Dictionary<ILogSource, string> sources = new(ReferenceEqualityComparer.Instance);
    private string stage;
    private enum Severity { None, Error, StartupError, Fatal, Failure }

    private Severity issuePriority;
    private volatile bool started;

    private AndroidCrashReport(string directory) => this.directory = directory;

    internal static void Initialize()
    {
        try
        {
            var path = Environment.GetEnvironmentVariable("BEPINEX_REPORT_DIR");
            if (string.IsNullOrEmpty(path) || current != null) return;

            current = new AndroidCrashReport(path);
            SetStage("Preloader");
            current.Record($"BepInEx {typeof(Logger).Assembly.GetName().Version}, .NET {Environment.Version}", false);
            Logger.Listeners.Add(current);
        }
        catch (Exception) { /* Diagnostics must never prevent startup. */ }
    }

    internal static void Failure(string kind, object error) => current?.Record(error, true, kind);

    private static string Label(string text)
    {
        text = (text ?? "").Replace('\n', ' ').Replace('\r', ' ');
        return text.Length > 160 ? text[..160] + "..." : text;
    }

    // Persist the phase before entering plugin code. A native crash can end the
    // process without running a managed exception handler or a finally block.
    internal static void SetStage(string stage, PluginInfo loading = null)
    {
        if (current == null) return;
        try
        {
            lock (current.sync)
            {
                current.stage = stage;
                File.WriteAllText(Path.Combine(current.directory, "stage.txt"),
                                  $"{stage}\n{typeof(Logger).Assembly.GetName().Version}\n.NET {Environment.Version}\n{Label(loading?.ToString())}");
            }
        }
        catch (Exception) { }
    }

    internal static void PluginLoadFinished() => SetStage(current?.started == true ? "Runtime" : "Plugin loading");

    internal static void RegisterPlugin(PluginInfo info, Assembly assembly, ILogSource source)
    {
        if (current == null) return;
        try
        {
            lock (current.sync)
            {
                var name = Label(info.ToString());
                current.sources[source] = name;
                // A DLL can contain multiple plugins. Its frames alone are then ambiguous.
                current.assemblies[assembly] = current.assemblies.ContainsKey(assembly) ? null : name;
            }
        }
        catch (Exception) { }
    }

    internal static void StartupComplete(IEnumerable<PluginInfo> plugins)
    {
        if (current == null) return;

        current.started = true;
        SetStage("Runtime");
        try
        {
            File.WriteAllText(Path.Combine(current.directory, "ready"), "");
            var list = new StringBuilder();
            foreach (var plugin in plugins)
            {
                if (list.Length > 8192)
                {
                    list.AppendLine("[truncated]");
                    break;
                }

                if (plugin.Instance != null) list.AppendLine(Label(plugin.ToString()));
            }
            File.WriteAllText(Path.Combine(current.directory, "plugins.txt"), list.ToString());
        }
        catch (Exception) { }
    }

    public LogLevel LogLevelFilter => LogLevel.Fatal | LogLevel.Error | LogLevel.Warning | LogLevel.Message | LogLevel.Info;

    public void LogEvent(object sender, LogEventArgs args)
    {
        // Keep core startup milestones and plugin errors. Skip routine game and plugin output.
        var source = args.Source.SourceName;
        var coreStartup = !started && source is "BepInEx" or "Preloader" or "InteropManager" or "AssemblyPatcher";
        if (source == "Unity" || (!coreStartup && (args.Level & (LogLevel.Fatal | LogLevel.Error)) == 0))
            return;

        Record(args, args.Level == LogLevel.Fatal || (coreStartup && args.Level == LogLevel.Error));
    }

    private string FindPlugin(LogEventArgs entry, Exception exception)
    {
        if (entry != null && sources.TryGetValue(entry.Source, out var name)) return name;
        if (exception == null || assemblies.Count == 0) return "";

        try
        {
            foreach (var frame in new StackTrace(exception, false).GetFrames())
            {
                var assembly = frame.GetMethod()?.Module.Assembly;
                if (assembly != null && assemblies.TryGetValue(assembly, out name)) return name ?? "";
            }
        }
        catch (Exception) { /* Dynamic methods can lack assembly metadata. */ }
        return "";
    }

    private void Record(object value, bool failure, string kind = null)
    {
        try
        {
            var entry = value as LogEventArgs;
            var data = entry == null ? value : entry.Data;
            var message = data?.ToString() ?? "";
            if (message.Length > EntryChars) message = message[..EntryChars] + " [truncated]";
            var now = DateTime.UtcNow;

            lock (sync)
            {
                var path = Path.Combine(directory, "managed.txt");
                var file = new FileInfo(path);
                if (file.Exists && file.Length >= ChunkBytes)
                    File.Move(path, Path.Combine(directory, "managed-old.txt"), true);

                // Close each entry before returning. A process crash may skip all shutdown handlers.
                var prefix = entry != null ? $"[{entry.Level,-7}:{Label(entry.Source.SourceName),10}] " :
                             kind == null ? "" : kind + ": ";
                File.AppendAllText(path, $"{now:HH:mm:ss.fff}Z {prefix}{message}\n");

                // Retain the most useful event even after the log rotates. A logged
                // error does not establish that the process crashed.
                if (failure || entry?.Level == LogLevel.Error)
                {
                    var priority = kind != null ? Severity.Failure :
                                   entry?.Level == LogLevel.Fatal ? Severity.Fatal :
                                   failure ? Severity.StartupError : Severity.Error;
                    if (priority >= issuePriority)
                    {
                        var plugin = FindPlugin(entry, data as Exception);
                        kind ??= entry?.Level == LogLevel.Fatal ? "Managed fatal error" :
                                 failure ? "Managed startup error" : "Managed error";

                        // BaseChainloader also reports failures before a plugin instance exists.
                        const string loading = "Error loading [";
                        var end = message.IndexOf("]: ", StringComparison.Ordinal);
                        if (entry?.Source.SourceName == "BepInEx" && message.StartsWith(loading, StringComparison.Ordinal)
                            && end > loading.Length)
                        {
                            plugin = Label(message[loading.Length..end]);
                            message = message[(end + 3)..];
                            kind = "Plugin load failed";
                        }

                        // ReportFormatter reads four single-line fields followed by the full exception.
                        File.WriteAllText(Path.Combine(directory, "managed-failure.txt"),
                                          $"{kind}\n{now:O}\n{stage}\n{plugin}\n{message}");
                        issuePriority = priority;
                    }
                }

                // The launcher exports the report when this marker closes.
                if (failure) File.WriteAllText(Path.Combine(directory, "failed"), "");
            }
        }
        catch (Exception) { /* A bad log object or full filesystem must not break other listeners. */ }
    }

    public void Dispose() { }
}
