// Starts targetcore-tools.jar as a language server for C/C++ files. All logic lives in the jar.
// The server registers its own commands (targetcore.live.*) through the language client.
import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { LanguageClient, LanguageClientOptions, ServerOptions, TransportKind } from 'vscode-languageclient/node';

let client: LanguageClient | undefined;

function javaExecutable(config: vscode.WorkspaceConfiguration): string {
  const configured = config.get<string>('java.path', '').trim();
  if (configured) {
    return configured;
  }
  const home = process.env.JAVA_HOME;
  if (home) {
    const candidate = path.join(home, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return 'java';
}

function serverJar(context: vscode.ExtensionContext, config: vscode.WorkspaceConfiguration): string {
  const configured = config.get<string>('server.jar', '').trim();
  return configured || context.asAbsolutePath(path.join('server', 'targetcore-tools.jar'));
}

async function start(context: vscode.ExtensionContext): Promise<void> {
  const config = vscode.workspace.getConfiguration('targetcoreTools');
  const jar = serverJar(context, config);
  if (!fs.existsSync(jar)) {
    void vscode.window.showErrorMessage(`TargetCore Tools: server jar not found: ${jar}`);
    return;
  }
  const serverOptions: ServerOptions = {
    command: javaExecutable(config),
    args: ['--enable-native-access=ALL-UNNAMED', '-jar', jar, 'lsp'],
    transport: TransportKind.stdio,
  };
  const clientOptions: LanguageClientOptions = {
    documentSelector: [
      { scheme: 'file', language: 'cpp' },
      { scheme: 'file', language: 'c' },
    ],
    initializationOptions: {
      extraRoots: config.get<string[]>('extraRoots', []),
      // container_check (PLAN-CPP23.md N2); empty: the server's own default, if any.
      ...(config.get<string>('containerCheck', '').trim() ? { containerCheck: config.get<string>('containerCheck', '').trim() } : {}),
    },
    synchronize: {
      // .mki: a hub container saved, added or removed is checked again (the editor never opens one as C++).
      fileEvents: vscode.workspace.createFileSystemWatcher('**/*.{cpp,cc,cxx,h,hpp,hxx,inl,mki}'),
    },
  };
  client = new LanguageClient('targetcoreTools', 'TargetCore Tools', serverOptions, clientOptions);
  await client.start();
}

// The message debugger (observe, break and step): `java -jar targetcore-tools.jar dap` per session.
class DebugAdapterFactory implements vscode.DebugAdapterDescriptorFactory {
  constructor(private readonly context: vscode.ExtensionContext) {}

  createDebugAdapterDescriptor(): vscode.ProviderResult<vscode.DebugAdapterDescriptor> {
    const config = vscode.workspace.getConfiguration('targetcoreTools');
    const jar = serverJar(this.context, config);
    if (!fs.existsSync(jar)) {
      throw new Error(`TargetCore Tools: server jar not found: ${jar}`);
    }
    return new vscode.DebugAdapterExecutable(javaExecutable(config), [
      '--enable-native-access=ALL-UNNAMED',
      '-jar',
      jar,
      'dap',
    ]);
  }
}

// Code lenses ask for this with [uri, position, locations] in LSP form.
async function showReferences(uri: string, position: { line: number; character: number },
  locations: { uri: string; range: { start: { line: number; character: number }; end: { line: number; character: number } } }[]): Promise<void> {
  const pos = (p: { line: number; character: number }) => new vscode.Position(p.line, p.character);
  await vscode.commands.executeCommand('editor.action.showReferences', vscode.Uri.parse(uri), pos(position),
    locations.map((l) => new vscode.Location(vscode.Uri.parse(l.uri), new vscode.Range(pos(l.range.start), pos(l.range.end)))));
}

// Live figures: the language server attaches to a node itself, with a launch.json
// "targetcore" attach configuration. A node takes one adapter at a time, so not while debugging it.
async function liveAttach(): Promise<void> {
  const folder = vscode.workspace.workspaceFolders?.[0];
  const all = vscode.workspace.getConfiguration('launch', folder?.uri).get<Record<string, unknown>[]>('configurations', []);
  const configs = all.filter((c) => c['type'] === 'targetcore');
  if (configs.length === 0) {
    void vscode.window.showErrorMessage('TargetCore: add a "targetcore" attach configuration to launch.json first.');
    return;
  }
  let chosen = configs[0];
  if (configs.length > 1) {
    const pick = await vscode.window.showQuickPick(configs.map((c) => String(c['name'])), { placeHolder: 'Node to attach to' });
    if (!pick) {
      return;
    }
    chosen = configs.find((c) => c['name'] === pick) ?? chosen;
  }
  const expand = (v: unknown): unknown =>
    typeof v === 'string' ? v.replace(/\$\{workspaceFolder\}/g, folder?.uri.fsPath ?? '') : Array.isArray(v) ? v.map(expand) : v;
  const args: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(chosen)) {
    args[k] = expand(v);
  }
  try {
    const result = await vscode.commands.executeCommand<string>('targetcore.live.attach', args);
    void vscode.window.showInformationMessage(`TargetCore ${result}`);
  } catch (e) {
    void vscode.window.showErrorMessage(`TargetCore: ${e instanceof Error ? e.message : String(e)}`);
  }
}

// The C++23 attach agent serves \\.\pipe\kgn-attach-<pid> (Windows). Lists those pipes with each
// process's image name and returns the chosen PID, for ${command:targetcoreTools.pickKgnAttachProcess}.
async function pickKgnAttachProcess(): Promise<string | undefined> {
  if (process.platform !== 'win32') {
    void vscode.window.showErrorMessage('kgn-attach pipes exist on Windows only.');
    return undefined;
  }
  let pids: string[];
  try {
    pids = fs.readdirSync('\\\\.\\pipe\\')
      .filter((n) => /^kgn-attach-\d+$/.test(n))
      .map((n) => n.substring('kgn-attach-'.length));
  } catch (e) {
    void vscode.window.showErrorMessage(`Cannot list named pipes: ${e}`);
    return undefined;
  }
  if (pids.length === 0) {
    void vscode.window.showWarningMessage('No running program serves kgn-attach (no \\\\.\\pipe\\kgn-attach-<pid>).');
    return undefined;
  }
  const names = new Map<string, string>();
  try {
    const out = require('child_process').execFileSync('tasklist', ['/FO', 'CSV', '/NH'], { encoding: 'utf8' }) as string;
    for (const line of out.split(/\r?\n/)) {
      const cols = line.split('","').map((c) => c.replace(/^"|"$/g, ''));
      if (cols.length > 1) names.set(cols[1], cols[0]);
    }
  } catch {
    // names are a convenience; the PIDs alone still work
  }
  const pick = await vscode.window.showQuickPick(
    pids.map((pid) => ({ label: names.get(pid) ?? `pid ${pid}`, description: `pid ${pid}`, pid })),
    { placeHolder: 'Attach to which program serving kgn-attach?' });
  return pick?.pid;
}

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  context.subscriptions.push(
    vscode.commands.registerCommand('targetcoreTools.pickKgnAttachProcess', pickKgnAttachProcess),
    vscode.commands.registerCommand('targetcore.showReferences', showReferences),
    vscode.commands.registerCommand('targetcoreTools.liveAttach', liveAttach),
    vscode.commands.registerCommand('targetcoreTools.liveDetach', async () => {
      const result = await vscode.commands.executeCommand<string>('targetcore.live.detach');
      void vscode.window.showInformationMessage(`TargetCore live: ${result}`);
    }),
    vscode.commands.registerCommand('targetcoreTools.restart', async () => {
      await client?.stop();
      client = undefined;
      await start(context);
    }),
    vscode.debug.registerDebugAdapterDescriptorFactory('targetcore', new DebugAdapterFactory(context)),
  );
  await start(context);
}

export async function deactivate(): Promise<void> {
  await client?.stop();
}
