// The editor side (Phase 6 step 2). Visual Studio does not start a language server on C++ files
// (PLAN.md, spike of 11 Dec 2026), so this extension is the jar's LSP client itself: it starts
// `java -jar targetcore-tools.jar lsp`, keeps the open C/C++ documents in sync, and asks for hover,
// diagnostics and targetcore/sites. All answers come from the jar.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using Newtonsoft.Json.Linq;
using StreamJsonRpc;

namespace Ivyware.TargetcoreTools.Vsix
{
    /// <summary>One LSP diagnostic, 0-based like LSP.</summary>
    internal sealed class Diag
    {
        public int Line, Column, EndLine, EndColumn, Severity;
        public string Message, Code;
    }

    /// <summary>One handler or sender from targetcore/sites; Line and Column are 0-based.</summary>
    internal sealed class Site
    {
        public string File, Name, Kind;
        public int Line, Column;
        public bool SameWire;
    }

    internal sealed class LanguageService
    {
        public static readonly LanguageService Instance = new LanguageService();

        private readonly object gate = new object();
        private readonly Dictionary<string, Doc> docs = new Dictionary<string, Doc>(StringComparer.OrdinalIgnoreCase);
        private readonly Dictionary<string, List<Diag>> diagnostics = new Dictionary<string, List<Diag>>(StringComparer.OrdinalIgnoreCase);
        private Server server;

        /// <summary>Raised with a file's full path when its diagnostics change (any thread).</summary>
        public event Action<string> DiagnosticsChanged;

        private sealed class Doc
        {
            public int Version;
            public string Text;
        }

        private sealed class Server
        {
            public string Root;
            public Process Process;
            public JsonRpc Rpc;
            public Task Ready;
        }

        // ---- documents ---------------------------------------------------------------------

        public void Opened(string path, string text)
        {
            Server s;
            bool started;
            lock (gate)
            {
                docs[path] = new Doc { Version = 1, Text = text };
                s = EnsureServer(path, out started);
            }
            if (started) return; // a new server was just sent every open document of its root, this one too
            Notify(s, "textDocument/didOpen", new JObject
            {
                ["textDocument"] = new JObject
                {
                    ["uri"] = Uri(path), ["languageId"] = "cpp", ["version"] = 1, ["text"] = text,
                },
            });
        }

        public void Changed(string path, string text)
        {
            Server s;
            int version;
            lock (gate)
            {
                if (!docs.TryGetValue(path, out Doc d)) return;
                if (d.Text == text) return;
                d.Text = text;
                version = ++d.Version;
                // Only the server of this file's root gets the edit. After a file of another project
                // was opened the current server is that project's: the text is kept here, and sent
                // when an open or a request moves the server back (EnsureServer). An edit never
                // starts a server, so typing in two projects in turn does not restart the JVM.
                s = server != null && Under(path, server.Root) ? server : null;
            }
            Notify(s, "textDocument/didChange", new JObject
            {
                ["textDocument"] = new JObject { ["uri"] = Uri(path), ["version"] = version },
                ["contentChanges"] = new JArray(new JObject { ["text"] = text }),
            });
        }

        public void Closed(string path)
        {
            Server s;
            lock (gate)
            {
                if (!docs.Remove(path)) return;
                s = server != null && Under(path, server.Root) ? server : null; // another root's server never had it open
            }
            Notify(s, "textDocument/didClose", new JObject { ["textDocument"] = new JObject { ["uri"] = Uri(path) } });
        }

        public IReadOnlyList<Diag> DiagnosticsOf(string path)
        {
            lock (gate)
            {
                return diagnostics.TryGetValue(path, out List<Diag> l) ? l : (IReadOnlyList<Diag>)Array.Empty<Diag>();
            }
        }

        public IReadOnlyDictionary<string, List<Diag>> AllDiagnostics()
        {
            lock (gate)
            {
                return diagnostics.ToDictionary(e => e.Key, e => e.Value, StringComparer.OrdinalIgnoreCase);
            }
        }

        // ---- requests ----------------------------------------------------------------------

        /// <summary>The hover markdown at a position, or null off a message symbol.</summary>
        public async Task<string> HoverAsync(string path, int line, int character, CancellationToken ct)
        {
            JToken r = await RequestAsync(path, "textDocument/hover", Position(path, line, character), ct);
            JToken contents = r?["contents"];
            if (contents == null || contents.Type == JTokenType.Null) return null;
            return contents.Type == JTokenType.Object ? (string)contents["value"] : contents.ToString();
        }

        /// <summary>targetcore/sites: the symbol at the position (null off a message) and its handlers or senders.</summary>
        public async Task<(string Symbol, List<Site> Sites)> SitesAsync(string path, int line, int character, string kind, CancellationToken ct)
        {
            JObject p = Position(path, line, character);
            p["kind"] = kind;
            JToken r = await RequestAsync(path, "targetcore/sites", p, ct);
            var sites = new List<Site>();
            if (r == null || r.Type == JTokenType.Null) return (null, sites);
            foreach (JToken s in (JArray)r["sites"] ?? new JArray())
            {
                JToken start = s["location"]["range"]["start"];
                sites.Add(new Site
                {
                    File = new Uri((string)s["location"]["uri"]).LocalPath,
                    Line = (int)start["line"],
                    Column = (int)start["character"],
                    Name = (string)s["name"],
                    Kind = (string)s["kind"],
                    SameWire = (bool?)s["sameWire"] ?? false,
                });
            }
            JToken symbol = r["symbol"];
            return (symbol == null || symbol.Type == JTokenType.Null ? null : (string)symbol, sites);
        }

        private async Task<JToken> RequestAsync(string path, string method, JObject args, CancellationToken ct)
        {
            Server s;
            lock (gate) s = EnsureServer(path, out _);
            await s.Ready.ConfigureAwait(false);
            return await s.Rpc.InvokeWithParameterObjectAsync<JToken>(method, args, ct).ConfigureAwait(false);
        }

        private static JObject Position(string path, int line, int character) => new JObject
        {
            ["textDocument"] = new JObject { ["uri"] = Uri(path) },
            ["position"] = new JObject { ["line"] = line, ["character"] = character },
        };

        private static string Uri(string path) => new Uri(path).AbsoluteUri;

        private static void Notify(Server s, string method, JObject args)
        {
            if (s == null) return;
            s.Ready.ContinueWith(t =>
            {
                if (t.Status == TaskStatus.RanToCompletion) _ = s.Rpc.NotifyWithParameterObjectAsync(method, args);
            }, TaskScheduler.Default);
        }

        // ---- the server process ------------------------------------------------------------

        /// <summary>
        /// The project root of a file (<see cref="ProjectRoot.Of"/>: the .sln/.git folder, or the
        /// outermost CMakePresets.json folder below it). Opening a file of another project restarts
        /// the server on that root (one project at a time, as one VS Code window).
        /// </summary>
        internal static string RootOf(string path) => ProjectRoot.Of(path);

        private static bool Under(string path, string root) =>
            path.StartsWith(root.TrimEnd('\\') + "\\", StringComparison.OrdinalIgnoreCase);

        /// <summary>
        /// The server for a file's root, started (and the old one stopped) when the file is of another
        /// project; <paramref name="started"/> says so. Called under the gate.
        /// </summary>
        private Server EnsureServer(string path, out bool started)
        {
            started = false;
            if (server != null && !server.Process.HasExited && Under(path, server.Root)) return server;
            string root = RootOf(path);
            if (server != null) Stop(server);
            lock (gate) diagnostics.Clear();
            server = Start(root);
            started = true;
            // Every open document of the new root, with its current text, the one that moved the
            // server here included (a request moves it too, and would otherwise leave that file
            // unopened, so its later edits were ignored). Documents of other roots are not sent.
            foreach (KeyValuePair<string, Doc> d in docs.Where(e => Under(e.Key, root)))
            {
                Notify(server, "textDocument/didOpen", new JObject
                {
                    ["textDocument"] = new JObject
                    {
                        ["uri"] = Uri(d.Key), ["languageId"] = "cpp", ["version"] = d.Value.Version, ["text"] = d.Value.Text,
                    },
                });
            }
            DiagnosticsChanged?.Invoke(null);
            return server;
        }

        private Server Start(string root)
        {
            var psi = new ProcessStartInfo(Settings.Java(), "--enable-native-access=ALL-UNNAMED -jar \"" + Settings.Jar() + "\" lsp")
            {
                UseShellExecute = false,
                RedirectStandardInput = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true,
                WorkingDirectory = root,
            };
            Log.Write("lsp: starting " + psi.FileName + " " + psi.Arguments + " on " + root);
            var p = Process.Start(psi);
            p.ErrorDataReceived += (o, e) => { if (e.Data != null) Log.Write("lsp stderr: " + e.Data); };
            p.BeginErrorReadLine();

            var handler = new HeaderDelimitedMessageHandler(p.StandardInput.BaseStream, p.StandardOutput.BaseStream, new JsonMessageFormatter());
            var rpc = new JsonRpc(handler);
            var s = new Server { Root = root, Process = p, Rpc = rpc };
            // Bound to this server: a publish from a server already replaced (it may still be
            // re-indexing while it shuts down) is dropped, not put back after the switch cleared.
            rpc.AddLocalRpcMethod(typeof(Publisher).GetMethod(nameof(Publisher.On)), new Publisher(this, s),
                new JsonRpcMethodAttribute("textDocument/publishDiagnostics") { UseSingleObjectParameterDeserialization = true });
            AddMethod(rpc, "window/logMessage", nameof(OnLogMessage));
            AddMethod(rpc, "window/showMessage", nameof(OnLogMessage));
            AddMethod(rpc, "workspace/codeLens/refresh", nameof(OnIgnoredRequest));
            AddMethod(rpc, "workspace/inlayHint/refresh", nameof(OnIgnoredRequest));
            AddMethod(rpc, "window/workDoneProgress/create", nameof(OnIgnoredRequest));
            AddMethod(rpc, "client/registerCapability", nameof(OnIgnoredRequest));
            rpc.Disconnected += (o, e) => Log.Write("lsp: disconnected (" + e.Reason + ") " + e.Description);
            rpc.StartListening();
            s.Ready = InitializeAsync(s);
            return s;
        }

        private void AddMethod(JsonRpc rpc, string name, string method)
        {
            MethodInfo m = typeof(LanguageService).GetMethod(method, BindingFlags.Instance | BindingFlags.NonPublic);
            rpc.AddLocalRpcMethod(m, this, new JsonRpcMethodAttribute(name) { UseSingleObjectParameterDeserialization = true });
        }

        private static async Task InitializeAsync(Server s)
        {
            var init = new JObject
            {
                ["processId"] = Process.GetCurrentProcess().Id,
                ["clientInfo"] = new JObject { ["name"] = "Visual Studio (TargetCore Tools)" },
                ["rootUri"] = Uri(s.Root),
                ["workspaceFolders"] = new JArray(new JObject { ["uri"] = Uri(s.Root), ["name"] = System.IO.Path.GetFileName(s.Root) }),
                ["capabilities"] = new JObject
                {
                    ["textDocument"] = new JObject
                    {
                        ["hover"] = new JObject { ["contentFormat"] = new JArray("markdown", "plaintext") },
                        ["publishDiagnostics"] = new JObject(),
                    },
                },
                ["initializationOptions"] = new JObject { ["extraRoots"] = new JArray() },
            };
            try
            {
                JToken r = await s.Rpc.InvokeWithParameterObjectAsync<JToken>("initialize", init).ConfigureAwait(false);
                Log.Write("lsp: initialized " + r?["serverInfo"]);
                await s.Rpc.NotifyWithParameterObjectAsync("initialized", new JObject()).ConfigureAwait(false);
            }
            catch (Exception e)
            {
                Log.Write("lsp: initialize failed: " + e);
                throw;
            }
        }

        private static void Stop(Server s)
        {
            Task.Run(async () =>
            {
                try
                {
                    await s.Rpc.InvokeWithParameterObjectAsync<JToken>("shutdown", null).ConfigureAwait(false);
                    await s.Rpc.NotifyAsync("exit").ConfigureAwait(false);
                }
                catch (Exception e)
                {
                    Log.Write("lsp: shutdown: " + e.Message);
                }
                if (!s.Process.WaitForExit(5000)) s.Process.Kill();
                s.Rpc.Dispose();
            });
        }

        /// <summary>Stops the server when Visual Studio closes.</summary>
        public void Shutdown()
        {
            lock (gate)
            {
                if (server != null) Stop(server);
                server = null;
            }
        }

        // ---- from the server ---------------------------------------------------------------

        /// <summary>One server's publishDiagnostics handler: it knows which server it listens to.</summary>
        private sealed class Publisher
        {
            private readonly LanguageService owner;
            private readonly Server from;

            public Publisher(LanguageService owner, Server from)
            {
                this.owner = owner;
                this.from = from;
            }

            public void On(JToken p) => owner.OnPublishDiagnostics(from, p);
        }

        private void OnPublishDiagnostics(Server from, JToken p)
        {
            string path = new Uri((string)p["uri"]).LocalPath;
            var list = new List<Diag>();
            foreach (JToken d in (JArray)p["diagnostics"] ?? new JArray())
            {
                list.Add(new Diag
                {
                    Line = (int)d["range"]["start"]["line"],
                    Column = (int)d["range"]["start"]["character"],
                    EndLine = (int)d["range"]["end"]["line"],
                    EndColumn = (int)d["range"]["end"]["character"],
                    Severity = (int?)d["severity"] ?? 1,
                    Message = (string)d["message"],
                    Code = d["code"]?.ToString(),
                });
            }
            lock (gate)
            {
                if (from != server)
                {
                    Log.Write("lsp: dropped diagnostics for " + path + " from the server on " + from.Root + " (replaced)");
                    return;
                }
                if (list.Count == 0) diagnostics.Remove(path);
                else diagnostics[path] = list;
            }
            DiagnosticsChanged?.Invoke(path);
        }

        private void OnLogMessage(JToken p) => Log.Write("lsp: " + (string)p["message"]);

        private object OnIgnoredRequest(JToken p) => null;
    }
}
