// Debug > Attach to TargetCore Node...: starts the message debugger on a node, with the same
// "targetcore" attach configurations VS Code uses (.vscode/launch.json beside the folder or solution).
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
                string folder = WorkspaceFolder();
                if (folder == null)
                {
                    Error("Open a folder or a solution first: the attach configurations are read from its .vscode\\launch.json.");
                    return;
                }
                string launchJson = LaunchConfigurations.Find(folder);
                if (launchJson == null)
                {
                    Error($"No .vscode\\launch.json found in {folder} or above it. Add a \"targetcore\" attach configuration, as for VS Code (see vsix\\README.md).");
                    return;
                }
                List<JObject> configs = LaunchConfigurations.Read(launchJson);
                if (configs.Count == 0)
                {
                    Error($"{launchJson} has no configuration with \"type\": \"targetcore\".");
                    return;
                }
                JObject chosen = configs.Count == 1 ? configs[0] : Pick(configs);
                if (chosen == null) return;

                string workspace = Path.GetDirectoryName(Path.GetDirectoryName(launchJson));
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

        private static JObject Pick(List<JObject> configs)
        {
            var list = new ListBox { Margin = new Thickness(8), MinHeight = 120 };
            foreach (JObject c in configs) list.Items.Add((string)c["name"] ?? "(unnamed)");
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
                Width = 360,
                Height = 240,
                WindowStartupLocation = WindowStartupLocation.CenterOwner,
                ResizeMode = ResizeMode.NoResize,
                ShowInTaskbar = false,
            };
            ok.Click += (s, e) => window.DialogResult = true;
            list.MouseDoubleClick += (s, e) => window.DialogResult = true;
            return window.ShowDialog() == true && list.SelectedIndex >= 0 ? configs[list.SelectedIndex] : null;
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
