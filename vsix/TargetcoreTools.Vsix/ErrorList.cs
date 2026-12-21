// Diagnostics: what the jar publishes goes to the Error List (source "TargetCore") and as squiggles
// in open C/C++ editors.
using System;
using System.Collections.Generic;
using System.ComponentModel.Composition;
using Microsoft.VisualStudio.Shell;
using Microsoft.VisualStudio.Text;
using Microsoft.VisualStudio.Text.Adornments;
using Microsoft.VisualStudio.Text.Tagging;
using Microsoft.VisualStudio.Utilities;

namespace Ivyware.TargetcoreTools.Vsix
{
    /// <summary>The Error List side; created once, on the first diagnostics.</summary>
    internal static class ErrorList
    {
        private static ErrorListProvider provider;
        private static bool hooked;

        /// <summary>Starts following the language service's diagnostics (idempotent).</summary>
        public static void Hook()
        {
            if (hooked) return;
            hooked = true;
            LanguageService.Instance.DiagnosticsChanged += path =>
            {
                _ = ThreadHelper.JoinableTaskFactory.RunAsync(async () =>
                {
                    await ThreadHelper.JoinableTaskFactory.SwitchToMainThreadAsync();
                    Refresh();
                });
            };
        }

        private static void Refresh()
        {
            ThreadHelper.ThrowIfNotOnUIThread();
            if (provider == null)
            {
                provider = new ErrorListProvider(ServiceProvider.GlobalProvider)
                {
                    ProviderName = "TargetCore",
                    ProviderGuid = new Guid("5b7c1e44-8d0a-4c1f-9a43-7a8f2c6d1e90"),
                };
            }
            provider.SuspendRefresh();
            try
            {
                provider.Tasks.Clear();
                foreach (KeyValuePair<string, List<Diag>> file in LanguageService.Instance.AllDiagnostics())
                {
                    foreach (Diag d in file.Value)
                    {
                        var task = new ErrorTask
                        {
                            Document = file.Key,
                            Line = d.Line,
                            Column = d.Column,
                            Text = (d.Code == null ? "" : d.Code + ": ") + d.Message,
                            ErrorCategory = d.Severity == 1 ? TaskErrorCategory.Error
                                : d.Severity == 2 ? TaskErrorCategory.Warning : TaskErrorCategory.Message,
                            Category = TaskCategory.CodeSense,
                        };
                        task.Navigate += (s, e) =>
                        {
                            ThreadHelper.ThrowIfNotOnUIThread();
                            FindSites.Open(file.Key, d.Line, d.Column);
                        };
                        provider.Tasks.Add(task);
                    }
                }
            }
            finally
            {
                provider.ResumeRefresh();
            }
        }
    }

    [Export(typeof(ITaggerProvider))]
    [ContentType(CppContent.Type)]
    [TagType(typeof(IErrorTag))]
    internal sealed class SquiggleProvider : ITaggerProvider
    {
        public ITagger<T> CreateTagger<T>(ITextBuffer buffer) where T : ITag
        {
            ErrorList.Hook();
            return buffer.Properties.GetOrCreateSingletonProperty(() => new Squiggles(buffer)) as ITagger<T>;
        }
    }

    internal sealed class Squiggles : ITagger<IErrorTag>
    {
        private readonly ITextBuffer buffer;

        public event EventHandler<SnapshotSpanEventArgs> TagsChanged;

        public Squiggles(ITextBuffer buffer)
        {
            this.buffer = buffer;
            // DiagnosticsChanged comes on the JSON-RPC thread or a request's; the editor wants
            // TagsChanged on its UI thread.
            LanguageService.Instance.DiagnosticsChanged += path =>
            {
                _ = ThreadHelper.JoinableTaskFactory.RunAsync(async () =>
                {
                    await ThreadHelper.JoinableTaskFactory.SwitchToMainThreadAsync();
                    string mine = CppContent.PathOf(buffer);
                    if (mine == null || (path != null && !path.Equals(mine, StringComparison.OrdinalIgnoreCase))) return;
                    ITextSnapshot s = buffer.CurrentSnapshot;
                    TagsChanged?.Invoke(this, new SnapshotSpanEventArgs(new SnapshotSpan(s, 0, s.Length)));
                });
            };
        }

        public IEnumerable<ITagSpan<IErrorTag>> GetTags(NormalizedSnapshotSpanCollection spans)
        {
            if (spans.Count == 0) yield break;
            string path = CppContent.PathOf(buffer);
            if (path == null) yield break;
            ITextSnapshot snap = spans[0].Snapshot;
            foreach (Diag d in LanguageService.Instance.DiagnosticsOf(path))
            {
                SnapshotSpan? span = SpanOf(snap, d);
                if (span == null || !spans.IntersectsWith(new NormalizedSnapshotSpanCollection(span.Value))) continue;
                string type = d.Severity == 1 ? PredefinedErrorTypeNames.SyntaxError
                    : d.Severity == 2 ? PredefinedErrorTypeNames.Warning : PredefinedErrorTypeNames.Suggestion;
                yield return new TagSpan<IErrorTag>(span.Value, new ErrorTag(type, "TargetCore: " + d.Message));
            }
        }

        /// <summary>The diagnostic's range in this snapshot, clamped (it may predate the last edit).</summary>
        private static SnapshotSpan? SpanOf(ITextSnapshot s, Diag d)
        {
            if (d.Line >= s.LineCount) return null;
            ITextSnapshotLine first = s.GetLineFromLineNumber(d.Line);
            ITextSnapshotLine last = s.GetLineFromLineNumber(Math.Min(d.EndLine, s.LineCount - 1));
            int start = first.Start + Math.Min(d.Column, first.Length);
            int end = last.Start + Math.Min(d.EndColumn, last.Length);
            if (end <= start) end = Math.Min(first.End, start + 1);
            return end > start ? new SnapshotSpan(s, start, end - start) : (SnapshotSpan?)null;
        }
    }
}
