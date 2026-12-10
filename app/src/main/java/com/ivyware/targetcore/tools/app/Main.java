package com.ivyware.targetcore.tools.app;

import com.ivyware.targetcore.tools.dap.DapMain;
import com.ivyware.targetcore.tools.debug.DebugIdCommand;
import com.ivyware.targetcore.tools.index.IndexCommand;
import com.ivyware.targetcore.tools.lsp.LspMain;
import com.ivyware.targetcore.tools.query.DiagnoseCommand;
import java.util.Arrays;
import java.util.List;

/** {@code java -jar targetcore-tools.jar lsp | dap | index <folder>... | diagnose <folder>... | debug-id} */
public final class Main {
    private Main() {}

    public static void main(String[] argv) {
        System.exit(run(argv));
    }

    static int run(String[] argv) {
        if (argv.length == 0) {
            return usage();
        }
        List<String> rest = Arrays.asList(argv).subList(1, argv.length);
        return switch (argv[0]) {
            case "lsp" -> LspMain.run(rest, System.err);
            case "dap" -> DapMain.run(rest, System.err);
            case "index" -> IndexCommand.run(rest, System.out, System.err);
            case "diagnose" -> DiagnoseCommand.run(rest, System.out, System.err);
            case "debug-id" -> DebugIdCommand.run(rest, System.out, System.err);
            default -> usage();
        };
    }

    private static int usage() {
        System.err.println("usage: targetcore-tools lsp | dap | index <folder>... [--extra <folder>] [--all] | diagnose <folder>... | debug-id [--dll-dir <folder>]");
        return 2;
    }
}
