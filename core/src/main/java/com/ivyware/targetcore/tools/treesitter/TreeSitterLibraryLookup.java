package com.ivyware.targetcore.tools.treesitter;

import io.github.treesitter.jtreesitter.NativeLibraryLookup;
import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;

/** jtreesitter SPI: points the binding at the bundled tree-sitter.dll. */
public final class TreeSitterLibraryLookup implements NativeLibraryLookup {
    @Override
    @SuppressWarnings("restricted") // loading the bundled tree-sitter.dll is the point
    public SymbolLookup get(Arena arena) {
        return SymbolLookup.libraryLookup(Natives.treeSitter(), arena);
    }
}
