// Starts targetcore-tools.jar as a language server for C/C++ files. All logic lives in the jar.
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
    initializationOptions: { extraRoots: config.get<string[]>('extraRoots', []) },
    synchronize: {
      fileEvents: vscode.workspace.createFileSystemWatcher('**/*.{cpp,cc,cxx,h,hpp,hxx,inl}'),
    },
  };
  client = new LanguageClient('targetcoreTools', 'TargetCore Tools', serverOptions, clientOptions);
  await client.start();
}

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  context.subscriptions.push(
    vscode.commands.registerCommand('targetcoreTools.restart', async () => {
      await client?.stop();
      client = undefined;
      await start(context);
    }),
  );
  await start(context);
}

export async function deactivate(): Promise<void> {
  await client?.stop();
}
