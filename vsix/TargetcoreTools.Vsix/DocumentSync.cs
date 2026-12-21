// Keeps the jar's view of open C/C++ documents current: didOpen when a buffer first gets a view,
// didChange (whole text, debounced) as it is edited, didClose when its last view closes.
using System;
using System.ComponentModel.Composition;
using System.Threading;
using Microsoft.VisualStudio.Text;
using Microsoft.VisualStudio.Text.Editor;
using Microsoft.VisualStudio.Utilities;

namespace Ivyware.TargetcoreTools.Vsix
{
    internal static class CppContent
    {
        /// <summary>Visual Studio's content type for C and C++ sources and headers.</summary>
        public const string Type = "C/C++";

        /// <summary>The file behind a buffer, or null for one with no file.</summary>
        public static string PathOf(ITextBuffer buffer) =>
            buffer.Properties.TryGetProperty(typeof(ITextDocument), out ITextDocument doc)
                && !string.IsNullOrEmpty(doc.FilePath) && System.IO.Path.IsPathRooted(doc.FilePath)
                ? doc.FilePath : null;
    }

    [Export(typeof(IWpfTextViewCreationListener))]
    [ContentType(CppContent.Type)]
    [TextViewRole(PredefinedTextViewRoles.Document)]
    internal sealed class DocumentSync : IWpfTextViewCreationListener
    {
        private const int DebounceMs = 400;

        private sealed class Tracked
        {
            public int Views;
            public Timer Timer;
        }

        public void TextViewCreated(IWpfTextView view)
        {
            ITextBuffer buffer = view.TextBuffer;
            string path = CppContent.PathOf(buffer);
            if (path == null) return;
            ErrorList.Hook();

            Tracked t = buffer.Properties.GetOrCreateSingletonProperty(() => new Tracked());
            if (t.Views++ == 0)
            {
                try
                {
                    LanguageService.Instance.Opened(path, buffer.CurrentSnapshot.GetText());
                }
                catch (Exception e)
                {
                    Log.Write("didOpen " + path + ": " + e);
                }
                t.Timer = new Timer(_ => Send(buffer, path), null, Timeout.Infinite, Timeout.Infinite);
                buffer.Changed += (s, e) => t.Timer?.Change(DebounceMs, Timeout.Infinite);
            }
            view.Closed += (s, e) =>
            {
                if (--t.Views > 0) return;
                t.Timer?.Dispose();
                t.Timer = null;
                LanguageService.Instance.Closed(path);
                buffer.Properties.RemoveProperty(typeof(Tracked));
            };
        }

        private static void Send(ITextBuffer buffer, string path)
        {
            try
            {
                LanguageService.Instance.Changed(path, buffer.CurrentSnapshot.GetText());
            }
            catch (Exception e)
            {
                Log.Write("didChange " + path + ": " + e);
            }
        }

        /// <summary>Sends a pending edit now, so a request sees the text the user sees.</summary>
        public static void Flush(ITextBuffer buffer)
        {
            string path = CppContent.PathOf(buffer);
            if (path != null) LanguageService.Instance.Changed(path, buffer.CurrentSnapshot.GetText());
        }
    }
}
