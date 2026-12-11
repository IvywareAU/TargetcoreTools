// Debug > Attach to TargetCore Node...: starts the message debugger on a node, with the same
// "targetcore" attach configurations VS Code uses (.vscode/launch.json beside the folder or solution),
// and every running C++23 program serving \\.\pipe\kgn-attach-* (PLAN-CPP23.md V2).
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using Microsoft.VisualStudio;
using Microsoft.VisualStudio.Shell;
using Microsoft.VisualStudio.Shell.Interop;
using Newtonsoft.Json.Linq;

namespace Ivyware.TargetcoreTools.Vsix
{
    internal sealed class AttachCommand
    {
        /// <summary>The Debug Adapter Host engine registered in DebugEngine.pkgdef.</summary>
        public static readonly Guid EngineGuid = new Guid("c128fb14-e152-4d53-9def-5c82f009705f");

        private readonly AsyncPackage package;

        public AttachCommand(AsyncPackage package)
        {
            this.package = package;
        }

        public void Execute()
        {
            ThreadHelper.ThrowIfNotOnUIThread();
            try
            {
                // The launch.json configurations (legacy nodes, saved C++23 ones), then every running
                // program serving kgn-attach (PLAN-CPP23.md V2): a C++23 folder such as Calculator needs
                // no launch.json.
                string folder = WorkspaceFolder();
                string launchJson = folder == null ? null : LaunchConfigurations.Find(folder);
                List<JObject> configs = launchJson == null ? new List<JObject>() : LaunchConfigurations.Read(launchJson);
                List<KgnAttachProgram> programs = KgnAttachProcesses.List();
                if (configs.Count == 0 && programs.Count == 0)
                {
                    Error((launchJson == null
                              ? $"No .vscode\\launch.json found in {folder ?? "the open folder"} or above it, "
                              : $"{launchJson} has no configuration with \"type\": \"targetcore\", ")
                          + "and no running program serves kgn-attach (no \\\\.\\pipe\\kgn-attach-*). Start the C++23 program, "
                          + "or add a \"targetcore\" attach configuration as for VS Code (see vsix\\README.md).");
                    return;
                }
                var labels = configs.Select(c => (string)c["name"] ?? "(unnamed)")
                    .Concat(programs.Select(p => p.Label)).ToList();
                int index = labels.Count == 1 ? 0 : Pick(labels);
                if (index < 0) return;

                JObject chosen;
                string workspace;
                if (index < configs.Count)
                {
                    chosen = configs[index];
                    workspace = Path.GetDirectoryName(Path.GetDirectoryName(launchJson));
                    if (LaunchConfigurations.AsksForProcess(chosen))
                    {
                        // VS Code's ${command:targetcoreTools.pickKgnAttachProcess}: choose here instead.
                        List<KgnAttachProgram> byPid = programs.Where(p => p.Pid.HasValue).ToList();
                        if (byPid.Count == 0)
                        {
                            Error("No running program serves kgn-attach (no \\\\.\\pipe\\kgn-attach-<pid>).");
                            return;
                        }
                        int p = byPid.Count == 1 ? 0 : Pick(byPid.Select(x => x.Label).ToList());
                        if (p < 0) return;
                        chosen = (JObject)chosen.DeepClone();
                        chosen["pid"] = byPid[p].Pid.Value;
                    }
                }
                else
                {
                    workspace = folder;
                    chosen = LaunchConfigurations.ForProgram(programs[index - configs.Count], folder);
                }
                JObject session = LaunchConfigurations.ForSession(chosen, workspace, Settings.Java(), Settings.Jar());
                string unexpanded = LaunchConfigurations.Unexpanded(session);
                if (unexpanded != null)
                {
                    Error($"\"{(string)chosen["name"]}\" uses {unexpanded}, which Visual Studio does not expand (only ${{workspaceFolder}}). For a C++23 program put its process id in \"pid\", or use \"pipe\".");
                    return;
                }
                Log.Write("attach: " + session.ToString(Newtonsoft.Json.Formatting.None));
                Launch(session, workspace);
            }
            catch (Exception e) when (e is IOException || e is Newtonsoft.Json.JsonException || e is COMException || e is InvalidOperationException)
            {
                Log.Write("attach failed: " + e);
                Error(e.Message);
            }
        }

        private void Launch(JObject session, string workspace)
        {
            ThreadHelper.ThrowIfNotOnUIThread();
            var debugger = (IVsDebugger4)Package.GetGlobalService(typeof(SVsShellDebugger));
            var target = new VsDebugTargetInfo4
            {
                dlo = (uint)DEBUG_LAUNCH_OPERATION.DLO_CreateProcess,
                bstrExe = (string)session["name"] ?? "TargetCore node",
                bstrCurDir = workspace,
                bstrOptions = session.ToString(Newtonsoft.Json.Formatting.None),
                guidLaunchDebugEngine = EngineGuid,
                LaunchFlags = (uint)__VSDBGLAUNCHFLAGS.DBGLAUNCH_StopDebuggingOnEnd,
            };
            var results = new VsDebugTargetProcessInfo[1];
            debugger.LaunchDebugTargets4(1, new[] { target }, results);
        }

        private string WorkspaceFolder()
        {
            ThreadHelper.ThrowIfNotOnUIThread();
            if (Package.GetGlobalService(typeof(SVsSolution)) is IVsSolution solution
                && solution.GetSolutionInfo(out string dir, out string _, out string _) == VSConstants.S_OK
                && !string.IsNullOrEmpty(dir))
            {
                return dir.TrimEnd('\\');
            }
            return null;
        }

        /// <summary>The index of the chosen label, or -1.</summary>
        private static int Pick(List<string> labels)
        {
            var list = new ListBox { Margin = new Thickness(8), MinHeight = 120 };
            foreach (string label in labels) list.Items.Add(label);
            list.SelectedIndex = 0;
            var ok = new Button { Content = "Attach", IsDefault = true, Margin = new Thickness(8), Padding = new Thickness(16, 2, 16, 2), HorizontalAlignment = HorizontalAlignment.Right };
            var panel = new DockPanel();
            DockPanel.SetDock(ok, Dock.Bottom);
            panel.Children.Add(ok);
            panel.Children.Add(list);
            var window = new Window
            {
                Title = "Attach to TargetCore Node",
                Content = panel,
                Width = 420,
                Height = 260,
                WindowStartupLocation = WindowStartupLocation.CenterOwner,
                ResizeMode = ResizeMode.NoResize,
                ShowInTaskbar = false,
            };
            ok.Click += (s, e) => window.DialogResult = true;
            list.MouseDoubleClick += (s, e) => window.DialogResult = true;
            return window.ShowDialog() == true ? list.SelectedIndex : -1;
        }

        private void Error(string text)
        {
            VsShellUtilities.ShowMessageBox(package, text, "TargetCore Tools", OLEMSGICON.OLEMSGICON_WARNING,
                OLEMSGBUTTON.OLEMSGBUTTON_OK, OLEMSGDEFBUTTON.OLEMSGDEFBUTTON_FIRST);
        }
    }

    /// <summary>The "targetcore" configurations of a VS Code launch.json, turned into a Debug Adapter Host session.</summary>
    internal static class LaunchConfigurations
    {
        /// <summary>The nearest .vscode\launch.json at or above the folder, or null.</summary>
        public static string Find(string folder)
        {
            for (var dir = new DirectoryInfo(folder); dir != null; dir = dir.Parent)
            {
                string candidate = Path.Combine(dir.FullName, ".vscode", "launch.json");
                if (File.Exists(candidate)) return candidate;
            }
            return null;
        }

        /// <summary>Its configurations with "type": "targetcore". launch.json may hold comments and trailing commas.</summary>
        public static List<JObject> Read(string launchJson)
        {
            JObject root = JObject.Parse(File.ReadAllText(launchJson));
            return (root["configurations"] as JArray ?? new JArray())
                .OfType<JObject>()
                .Where(c => (string)c["type"] == "targetcore")
                .ToList();
        }

        /// <summary>
        /// The session JSON: the configuration with ${workspaceFolder} expanded, request "attach", and the
        /// adapter to start (the host's $adapter and $adapterArgs).
        /// </summary>
        public static JObject ForSession(JObject config, string workspace, string java, string jar)
        {
            var session = (JObject)Expand(config.DeepClone(), workspace);
            session["request"] = "attach";
            session["$adapter"] = java;
            session["$adapterArgs"] = $"--enable-native-access=ALL-UNNAMED -jar \"{jar}\" dap";
            return session;
        }

        /// <summary>VS Code's process picker variable, which this command answers with its own list.</summary>
        public const string PickProcessVariable = "${command:targetcoreTools.pickKgnAttachProcess}";

        /// <summary>True when the configuration's "pid" is the process picker variable.</summary>
        public static bool AsksForProcess(JObject config)
        {
            return config["pid"] is JValue v && v.Type == JTokenType.String && ((string)v).Trim() == PickProcessVariable;
        }

        /// <summary>
        /// A configuration for a running C++23 program, as VS Code's "Attach to C++23 program" snippet makes:
        /// by "pid", or by "pipe" for a KGN_ATTACH name; the open folder is the source root for hop-stack frames.
        /// </summary>
        public static JObject ForProgram(KgnAttachProgram program, string folder)
        {
            var config = new JObject
            {
                ["type"] = "targetcore",
                ["request"] = "attach",
                ["name"] = program.Label,
            };
            if (program.Pid.HasValue) config["pid"] = program.Pid.Value;
            else config["pipe"] = program.Pipe;
            if (!string.IsNullOrEmpty(folder)) config["sourceRoots"] = new JArray(folder);
            return config;
        }

        /// <summary>The first ${...} variable left after expansion (a VS Code command variable), or null.</summary>
        public static string Unexpanded(JToken token)
        {
            switch (token)
            {
                case JValue v when v.Type == JTokenType.String:
                    var m = System.Text.RegularExpressions.Regex.Match((string)v, @"\$\{[^}]*\}");
                    return m.Success ? m.Value : null;
                case JContainer c:
                    return c.Children().Select(t => t is JProperty p ? Unexpanded(p.Value) : Unexpanded(t)).FirstOrDefault(x => x != null);
                default:
                    return null;
            }
        }

        private static JToken Expand(JToken token, string workspace)
        {
            switch (token)
            {
                case JValue v when v.Type == JTokenType.String:
                    return new JValue(((string)v).Replace("${workspaceFolder}", workspace));
                case JArray a:
                    return new JArray(a.Select(t => Expand(t, workspace)));
                case JObject o:
                    var copy = new JObject();
                    foreach (JProperty p in o.Properties()) copy[p.Name] = Expand(p.Value, workspace);
                    return copy;
                default:
                    return token;
            }
        }
    }
}
