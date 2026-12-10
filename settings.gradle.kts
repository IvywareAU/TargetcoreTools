rootProject.name = "TargetcoreTools"

// core: indexer, index model, Msgcore decoder (all logic)
// lsp, dap: thin front ends over core; they must not depend on each other
// app: the single jar's entry point (lsp | dap | index)
include("core", "lsp", "dap", "app")
