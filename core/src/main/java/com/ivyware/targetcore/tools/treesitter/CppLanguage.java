package com.ivyware.targetcore.tools.treesitter;

import io.github.treesitter.jtreesitter.Language;
import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;

/** The tree-sitter C++ grammar, loaded once from the bundled tree-sitter-cpp.dll. */
public final class CppLanguage {
    private CppLanguage() {}

    @SuppressWarnings("restricted") // loading the bundled grammar DLL is the point
    private static final class Holder {
        static final Language LANGUAGE = Language.load(
                SymbolLookup.libraryLookup(Natives.treeSitterCpp(), Arena.global()), "tree_sitter_cpp");
    }

    public static Language get() {
        return Holder.LANGUAGE;
    }
}
