using System;
using System.IO;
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
    private volatile bool started;

    private AndroidCrashReport(string directory) => this.directory = directory;

    internal static void Initialize()
    {
        try
        {
            var path = Environment.GetEnvironmentVariable("BEPINEX_REPORT_DIR");
            if (string.IsNullOrEmpty(path) || current != null) return;

            current = new AndroidCrashReport(path);
            current.Record($"BepInEx {typeof(Logger).Assembly.GetName().Version}, .NET {Environment.Version}", false);
            Logger.Listeners.Add(current);
        }
        catch (Exception) { /* Diagnostics must never prevent startup. */ }
    }

    internal static void Failure(string stage, object error) => current?.Record(error, true, stage);

    internal static void StartupComplete()
    {
        if (current == null) return;

        current.started = true;
        try { File.WriteAllText(Path.Combine(current.directory, "ready"), ""); }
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

    private void Record(object value, bool failure, string stage = null)
    {
        try
        {
            var message = value?.ToString() ?? "";
            if (message.Length > EntryChars) message = message[..EntryChars] + " [truncated]";

            lock (sync)
            {
                var path = Path.Combine(directory, "managed.txt");
                var file = new FileInfo(path);
                if (file.Exists && file.Length >= ChunkBytes)
                    File.Move(path, Path.Combine(directory, "managed-old.txt"), true);

                // Close each entry before returning. A process crash may skip all shutdown handlers.
                var prefix = stage == null ? "" : stage + ": ";
                File.AppendAllText(path, $"{DateTime.UtcNow:HH:mm:ss.fff}Z {prefix}{message}\n");

                // The launcher exports the report when this marker closes.
                if (failure) File.WriteAllText(Path.Combine(directory, "failed"), "");
            }
        }
        catch (Exception) { /* A bad log object or full filesystem must not break other listeners. */ }
    }

    public void Dispose() { }
}
