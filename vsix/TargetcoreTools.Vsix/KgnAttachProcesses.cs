// The C++23 programs serving kgn-attach on this machine (PLAN-CPP23.md V2), as VS Code's
// targetcoreTools.pickKgnAttachProcess lists them: \\.\pipe\kgn-attach-<pid> is a program's own pipe,
// any other \\.\pipe\kgn-attach-<name> one started with KGN_ATTACH=kgn-attach-<name>. A KGN_ATTACH
// name without the prefix cannot be told from any other pipe, so it is not listed.
// No Visual Studio types here, so the listing can be tried outside VS:
//   powershell -NoProfile -Command "Add-Type -Path KgnAttachProcesses.cs; [Ivyware.TargetcoreTools.Vsix.KgnAttachProcesses]::List()"
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;

namespace Ivyware.TargetcoreTools.Vsix
{
    /// <summary>One program serving kgn-attach: by process id (its own pipe) or by pipe name.</summary>
    public sealed class KgnAttachProgram
    {
        public int? Pid { get; set; }

        /// <summary>The pipe name without \\.\pipe\, for a pipe that does not end in a process id.</summary>
        public string Pipe { get; set; }

        /// <summary>The image name ("calculator.exe"), or null when the process has gone.</summary>
        public string Image { get; set; }

        public string Label => Pid.HasValue
            ? $"{Image ?? "process"} (pid {Pid.Value})"
            : $"pipe {Pipe}";

        public override string ToString() => Label;
    }

    public static class KgnAttachProcesses
    {
        public const string Prefix = "kgn-attach-";

        private static readonly Regex ByPid = new Regex(@"^kgn-attach-(\d+)$");

        /// <summary>Every \\.\pipe\kgn-attach-* on this machine: the pid ones in pid order, then the named ones.</summary>
        public static List<KgnAttachProgram> List()
        {
            var programs = new List<KgnAttachProgram>();
            foreach (string name in PipeNames().Where(n => n.StartsWith(Prefix, StringComparison.OrdinalIgnoreCase)).Distinct())
            {
                Match m = ByPid.Match(name);
                if (m.Success && int.TryParse(m.Groups[1].Value, out int pid))
                {
                    programs.Add(new KgnAttachProgram { Pid = pid, Image = ImageOf(pid) });
                }
                else
                {
                    programs.Add(new KgnAttachProgram { Pipe = name });
                }
            }
            return programs
                .OrderBy(p => p.Pid.HasValue ? 0 : 1)
                .ThenBy(p => p.Pid ?? 0)
                .ThenBy(p => p.Pipe, StringComparer.OrdinalIgnoreCase)
                .ToList();
        }

        private static string ImageOf(int pid)
        {
            try
            {
                using (Process p = Process.GetProcessById(pid))
                {
                    return p.ProcessName + ".exe";
                }
            }
            catch (Exception e) when (e is ArgumentException || e is InvalidOperationException)
            {
                return null; // gone since its pipe was listed; the pid alone still attaches if it is back
            }
        }

        /// <summary>The names in \\.\pipe\. FindFirstFile, because .NET Framework's Directory APIs refuse device paths.</summary>
        private static IEnumerable<string> PipeNames()
        {
            var names = new List<string>();
            IntPtr find = FindFirstFile(@"\\.\pipe\*", out WIN32_FIND_DATA data);
            if (find == InvalidHandle) return names;
            try
            {
                do
                {
                    names.Add(data.cFileName);
                } while (FindNextFile(find, out data));
            }
            finally
            {
                FindClose(find);
            }
            return names;
        }

        private static readonly IntPtr InvalidHandle = new IntPtr(-1);

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct WIN32_FIND_DATA
        {
            public uint dwFileAttributes;
            public System.Runtime.InteropServices.ComTypes.FILETIME ftCreationTime;
            public System.Runtime.InteropServices.ComTypes.FILETIME ftLastAccessTime;
            public System.Runtime.InteropServices.ComTypes.FILETIME ftLastWriteTime;
            public uint nFileSizeHigh;
            public uint nFileSizeLow;
            public uint dwReserved0;
            public uint dwReserved1;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)] public string cFileName;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 14)] public string cAlternateFileName;
        }

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr FindFirstFile(string lpFileName, out WIN32_FIND_DATA lpFindFileData);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool FindNextFile(IntPtr hFindFile, out WIN32_FIND_DATA lpFindFileData);

        [DllImport("kernel32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool FindClose(IntPtr hFindFile);
    }
}
