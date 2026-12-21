namespace YtUnblock.Service;

/// <summary>Well-known file-system locations owned by the service.</summary>
public static class ServicePaths
{
    public static string Root { get; } = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
        "YtUnblock");

    public static string LogsDir { get; } = Path.Combine(Root, "logs");

    public static string ServiceDir { get; } = Path.Combine(Root, "service");

    public static string SettingsFile { get; } = Path.Combine(Root, "service-settings.json");

    public static string PipeName => "YtUnblock.Svc.v1";

    public static string PipePath => @"\\.\pipe\" + PipeName;
}
