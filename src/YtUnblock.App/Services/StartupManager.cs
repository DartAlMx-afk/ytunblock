using System.Runtime.InteropServices;

namespace YtUnblock.App.Services;

/// <summary>
/// Creates/removes a Startup-folder shortcut. Registry is deliberately untouched.
/// </summary>
public static class StartupManager
{
    public const string AutostartArgument = "--autostart";

    public static string ShortcutPath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.Startup),
        "YtUnblock.lnk");

    public static bool IsEnabled => File.Exists(ShortcutPath);

    public static (bool Ok, string? Error) Apply(bool enabled)
    {
        try
        {
            if (!enabled)
            {
                if (File.Exists(ShortcutPath))
                {
                    File.Delete(ShortcutPath);
                }

                return (true, null);
            }

            var exe = Environment.ProcessPath;
            if (string.IsNullOrWhiteSpace(exe))
            {
                return (false, "Не удалось определить путь к приложению.");
            }

            var shellType = Type.GetTypeFromProgID("WScript.Shell");
            if (shellType is null)
            {
                return (false, "Системный компонент для ярлыков недоступен.");
            }

            object? shell = null;
            object? shortcut = null;
            try
            {
                shell = Activator.CreateInstance(shellType);
                if (shell is null)
                {
                    return (false, "Не удалось создать ярлык автозапуска.");
                }

                dynamic wsh = shell;
                shortcut = wsh.CreateShortcut(ShortcutPath);
                dynamic link = shortcut;
                link.TargetPath = exe;
                link.WorkingDirectory = AppContext.BaseDirectory;
                link.Arguments = AutostartArgument;
                link.Description = "YtUnblock — YouTube без VPN";
                link.Save();
            }
            finally
            {
                if (shortcut is not null)
                {
                    Marshal.FinalReleaseComObject(shortcut);
                }

                if (shell is not null)
                {
                    Marshal.FinalReleaseComObject(shell);
                }
            }

            return (true, null);
        }
        catch (Exception ex)
        {
            return (false, ex.Message);
        }
    }
}
