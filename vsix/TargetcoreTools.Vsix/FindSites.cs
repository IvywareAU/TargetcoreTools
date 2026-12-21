// Find Handlers / Find Senders (editor context menu): the jar's targetcore/sites for the message at
// the caret, listed in the "TargetCore" Output pane as file(line,col) lines (double-click jumps).
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using Microsoft;
using Microsoft.VisualStudio;
using Microsoft.VisualStudio.ComponentModelHost;
using Microsoft.VisualStudio.Editor;
using Microsoft.VisualStudio.Shell;
using Microsoft.VisualStudio.Shell.Interop;
using Microsoft.VisualStudio.Text;
using Microsoft.VisualStudio.Text.Editor;
using Microsoft.VisualStudio.TextManager.Interop;
using Task = System.Threading.Tasks.Task;

namespace Ivyware.TargetcoreTools.Vsix
{
    internal static class FindSites
    {
        private static readonly Guid PaneGuid = new Guid("0f6f2b8e-3e7a-4d39-9a1c-2c4b6f8a9d31");

        /// <summary>Runs for "handlers" or "senders" at the active editor's caret.</summary>
        public static async Task RunAsync(AsyncPackage package, string kind)
        {
            Log.Write("find " + kind);
            try
            {
                await RunCoreAsync(package, kind);
            }
            catch (Exception e)
            {
                Log.Write("find " + kind + " failed: " + e);
            }
        }

        private static async Task RunCoreAsync(AsyncPackage package, string kind)
        {
            await ThreadHelper.JoinableTaskFactory.SwitchToMainThreadAsync();
            IWpfTextView view = await ActiveViewAsync(package);
            string path = view == null ? null : CppContent.PathOf(view.TextBuffer);
            Log.Write("find " + kind + ": view " + (view != null) + ", file " + path);
            IVsOutputWindowPane pane = await PaneAsync(package);
            Log.Write("find " + kind + ": pane " + (pane != null));
            if (path == null)
            {
                Write(pane, "TargetCore: open a C/C++ file and put the caret on a message ID first.\n");
                return;
            }
            SnapshotPoint caret = view.Caret.Position.BufferPosition;
            ITextSnapshotLine line = caret.GetContainingLine();
            DocumentSync.Flush(view.TextBuffer);
            Write(pane, "Find " + Title(kind) + " in " + Path.GetFileName(path) + "(" + (line.LineNumber + 1) + "): asking targetcore-tools...\n");

            (string Symbol, List<Site> Sites) r;
            try
            {
                r = await LanguageService.Instance.SitesAsync(path, line.LineNumber, caret.Position - line.Start.Position, kind,
                    package.DisposalToken);
            }
            catch (Exception e)
            {
                Log.Write("sites: " + e);
                await ThreadHelper.JoinableTaskFactory.SwitchToMainThreadAsync();
                Write(pane, "TargetCore: the request failed: " + e.Message + " (log: " + Log.Path + ")\n");
                return;
            }
            Log.Write("find " + kind + ": " + (r.Symbol ?? "no symbol") + ", " + r.Sites.Count + " site(s)");
            await ThreadHelper.JoinableTaskFactory.SwitchToMainThreadAsync();
            Write(pane, Format(r.Symbol, kind, r.Sites));
            if (r.Sites.Count == 1) Open(r.Sites[0].File, r.Sites[0].Line, r.Sites[0].Column);
        }

        private static string Title(string kind) => kind == "handlers" ? "Handlers" : "Senders";

        /// <summary>The pane text: a header, then one navigable line per site.</summary>
        internal static string Format(string symbol, string kind, IReadOnlyList<Site> sites)
        {
            if (symbol == null) return "  No TargetCore message at the caret.\n";
            var b = new System.Text.StringBuilder();
            b.Append(Title(kind)).Append(" of ").Append(symbol).Append(": ").Append(sites.Count).Append('\n');
            var cache = new Dictionary<string, string[]>(StringComparer.OrdinalIgnoreCase);
            foreach (Site s in sites)
            {
                b.Append("  ").Append(s.File).Append('(').Append(s.Line + 1).Append(',').Append(s.Column + 1).Append("): ")
                    .Append(s.Kind).Append(s.SameWire ? " (same wire: " + s.Name + ")" : "")
                    .Append("  ").Append(SourceLine(cache, s.File, s.Line)).Append('\n');
            }
            return b.ToString();
        }

        private static string SourceLine(Dictionary<string, string[]> cache, string file, int line)
        {
            try
            {
                if (!cache.TryGetValue(file, out string[] lines)) cache[file] = lines = File.ReadAllLines(file);
                return line < lines.Length ? lines[line].Trim() : "";
            }
            catch (IOException)
            {
                return "";
            }
        }

        private static void Write(IVsOutputWindowPane pane, string text)
        {
            ThreadHelper.ThrowIfNotOnUIThread();
            pane.OutputStringThreadSafe(text);
            pane.Activate();
        }

        private static async System.Threading.Tasks.Task<IVsOutputWindowPane> PaneAsync(AsyncPackage package)
        {
            await ThreadHelper.JoinableTaskFactory.SwitchToMainThreadAsync();
            var output = await package.GetServiceAsync(typeof(SVsOutputWindow)) as IVsOutputWindow;
            Assumes.Present(output);
            Guid id = PaneGuid;
            if (output.GetPane(ref id, out IVsOutputWindowPane pane) != VSConstants.S_OK || pane == null)
            {
                output.CreatePane(ref id, "TargetCore", 1, 0);
                output.GetPane(ref id, out pane);
            }
            // Bring the Output window up on this pane.
            var shell = await package.GetServiceAsync(typeof(SVsUIShell)) as IVsUIShell;
            Guid outputWindow = new Guid(ToolWindowGuids80.Outputwindow);
            if (shell?.FindToolWindow((uint)__VSFINDTOOLWIN.FTW_fForceCreate, ref outputWindow, out IVsWindowFrame frame) == VSConstants.S_OK)
            {
                frame?.Show();
            }
            return pane;
        }

        /// <summary>
        /// The text view of the active document window. Not IVsTextManager.GetActiveView: that is
        /// the last text view with focus, which can be the Output window's after a command ran.
        /// </summary>
        private static async System.Threading.Tasks.Task<IWpfTextView> ActiveViewAsync(AsyncPackage package)
        {
            await ThreadHelper.JoinableTaskFactory.SwitchToMainThreadAsync();
            var selection = await package.GetServiceAsync(typeof(SVsShellMonitorSelection)) as IVsMonitorSelection;
            if (selection == null
                || selection.GetCurrentElementValue((uint)VSConstants.VSSELELEMID.SEID_DocumentFrame, out object value) != VSConstants.S_OK
                || !(value is IVsWindowFrame frame))
            {
                return null;
            }
            IVsTextView active = VsShellUtilities.GetTextView(frame);
            if (active == null) return null;
            var model = await package.GetServiceAsync(typeof(SComponentModel)) as IComponentModel;
            IWpfTextView view = model?.GetService<IVsEditorAdaptersFactoryService>().GetWpfTextView(active);
            return view != null && view.TextBuffer.ContentType.IsOfType(CppContent.Type) ? view : null;
        }

        /// <summary>Opens a file at a 0-based line and column.</summary>
        public static void Open(string file, int line, int column)
        {
            ThreadHelper.ThrowIfNotOnUIThread();
            try
            {
                VsShellUtilities.OpenDocument(ServiceProvider.GlobalProvider, file, Guid.Empty, out _, out _, out IVsWindowFrame frame, out IVsTextView view);
                frame?.Show();
                if (view != null)
                {
                    view.SetCaretPos(line, column);
                    view.CenterLines(line, 1);
                }
            }
            catch (Exception e)
            {
                Log.Write("open " + file + ": " + e.Message);
            }
        }
    }
}
