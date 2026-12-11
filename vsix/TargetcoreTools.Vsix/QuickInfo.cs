// Hover on message IDs: the jar's textDocument/hover shown as a QuickInfo item beside IntelliSense's
// own. The jar answers only on message symbols, so other C++ hovers are untouched.
using System;
using System.Collections.Generic;
using System.ComponentModel.Composition;
using System.Linq;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.VisualStudio.Language.Intellisense;
using Microsoft.VisualStudio.Language.StandardClassification;
using Microsoft.VisualStudio.Text;
using Microsoft.VisualStudio.Text.Adornments;
using Microsoft.VisualStudio.Text.Classification;
using Microsoft.VisualStudio.Utilities;

namespace Ivyware.TargetcoreTools.Vsix
{
    [Export(typeof(IAsyncQuickInfoSourceProvider))]
    [Name("TargetCore message QuickInfo")]
    [ContentType(CppContent.Type)]
    [Order]
    internal sealed class QuickInfoProvider : IAsyncQuickInfoSourceProvider
    {
        public IAsyncQuickInfoSource TryCreateQuickInfoSource(ITextBuffer buffer) =>
            buffer.Properties.GetOrCreateSingletonProperty(() => new QuickInfoSource(buffer));
    }

    internal sealed class QuickInfoSource : IAsyncQuickInfoSource
    {
        private readonly ITextBuffer buffer;

        public QuickInfoSource(ITextBuffer buffer) => this.buffer = buffer;

        public async Task<QuickInfoItem> GetQuickInfoItemAsync(IAsyncQuickInfoSession session, CancellationToken ct)
        {
            SnapshotPoint? trigger = session.GetTriggerPoint(buffer.CurrentSnapshot);
            string path = CppContent.PathOf(buffer);
            if (trigger == null || path == null) return null;
            ITextSnapshotLine line = trigger.Value.GetContainingLine();
            string markdown;
            try
            {
                DocumentSync.Flush(buffer);
                markdown = await LanguageService.Instance.HoverAsync(path, line.LineNumber, trigger.Value.Position - line.Start.Position, ct)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return null;
            }
            catch (Exception e)
            {
                Log.Write("hover: " + e.Message);
                return null;
            }
            if (string.IsNullOrWhiteSpace(markdown)) return null;

            ITrackingSpan span = buffer.CurrentSnapshot.CreateTrackingSpan(WordAt(trigger.Value), SpanTrackingMode.EdgeInclusive);
            return new QuickInfoItem(span, Render(markdown));
        }

        /// <summary>The identifier or string literal around a point (what the jar answers on).</summary>
        private static Span WordAt(SnapshotPoint p)
        {
            ITextSnapshotLine line = p.GetContainingLine();
            string text = line.GetText();
            int i = p.Position - line.Start.Position;
            int start = i, end = i;
            bool Part(char c) => char.IsLetterOrDigit(c) || c == '_' || c == ':' || c == '"';
            while (start > 0 && Part(text[start - 1])) start--;
            while (end < text.Length && Part(text[end])) end++;
            return new Span(line.Start.Position + start, Math.Max(0, end - start));
        }

        /// <summary>Markdown to stacked plain lines: headings and emphasis lose their marks; code fences go.</summary>
        internal static ContainerElement Render(string markdown)
        {
            var lines = new List<object>();
            foreach (string raw in markdown.Replace("\r", "").Split('\n'))
            {
                if (raw.StartsWith("```")) continue;
                string l = Regex.Replace(raw, @"^(#+|>)\s*", "");
                l = l.Replace("**", "").Replace("`", "");
                l = Regex.Replace(l, @"\[([^\]]*)\]\([^)]*\)", "$1");
                if (l.Length == 0 && lines.Count > 0 && IsBlank(lines.Last())) continue;
                lines.Add(new ClassifiedTextElement(new ClassifiedTextRun(PredefinedClassificationTypeNames.NaturalLanguage, l)));
            }
            return new ContainerElement(ContainerElementStyle.Stacked, lines);
        }

        private static bool IsBlank(object o) =>
            o is ClassifiedTextElement e && e.Runs.All(r => r.Text.Length == 0);

        public void Dispose() { }
    }
}
