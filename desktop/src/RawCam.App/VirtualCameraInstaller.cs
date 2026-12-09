using System.Runtime.InteropServices;

namespace RawCam.App;

/// <summary>
/// Installs or removes the RawCam virtual camera DirectShow filter.
///
/// The filter's registration code writes to HKCU\Software\Classes, so this needs
/// no elevation — the whole point is that enabling a webcam for this PC is one
/// click inside the app rather than an installer prompt.
/// </summary>
public static partial class VirtualCameraInstaller
{
    private const string DllName = "RawCamVirtualCamera.dll";

    /// <summary>CLSID of the filter; must match desktop/native/vcam.</summary>
    public const string ClassId = "{A7C4E5F1-9B32-4D6E-8F17-2C6D4B9E0A11}";

    private const string ClassesRoot = @"Software\Classes\CLSID\";
    private static IntPtr _moduleHandle = IntPtr.Zero;
    private static readonly object Gate = new();

    public static string DllPath =>
        Path.Combine(AppContext.BaseDirectory, DllName);

    /// <summary>True when Windows will list "RawCam Virtual Camera" as a capture device.</summary>
    public static bool IsInstalled
    {
        get
        {
            try
            {
                using var key = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(
                    ClassesRoot + ClassId + @"\InprocServer32");
                var server = key?.GetValue(null) as string;
                return !string.IsNullOrEmpty(server) &&
                       string.Equals(server, DllPath, StringComparison.OrdinalIgnoreCase);
            }
            catch
            {
                return false;
            }
        }
    }

    public static bool DllExists => File.Exists(DllPath);

    public static bool Install(out string error)
    {
        return InvokeRegistration(register: true, out error);
    }

    public static bool Uninstall(out string error)
    {
        return InvokeRegistration(register: false, out error);
    }

    private static bool InvokeRegistration(bool register, out string error)
    {
        error = "";
        if (!DllExists)
        {
            error = $"{DllName} is missing from {AppContext.BaseDirectory}";
            return false;
        }

        lock (Gate)
        {
            try
            {
                if (_moduleHandle == IntPtr.Zero)
                {
                    _moduleHandle = NativeLibrary.Load(DllPath);
                    if (_moduleHandle == IntPtr.Zero)
                    {
                        error = $"could not load {DllName}";
                        return false;
                    }
                }

                var entry = NativeLibrary.GetExport(
                    _moduleHandle, register ? "DllRegisterServer" : "DllUnregisterServer");

                var fn = Marshal.GetDelegateForFunctionPointer<DllEntry>(entry);
                var hr = fn();
                if (hr < 0)
                {
                    error = $"registration failed with0x{hr:X8}";
                    return false;
                }
                return true;
            }
            catch (Exception ex)
            {
                error = ex.Message;
                return false;
            }
        }
    }

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate int DllEntry();

    [LibraryImport("kernel32.dll", SetLastError = true, StringMarshalling = StringMarshalling.Utf16)]
    private static partial IntPtr LoadLibrary(string path);
}
