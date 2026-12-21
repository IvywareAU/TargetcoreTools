// The project root a file is indexed under (PLAN-CPP23.md V2). No Visual Studio types here, so the rule
// can be tried outside VS:
//   pwsh -NoProfile -Command "Add-Type -Path ProjectRoot.cs; [Ivyware.TargetcoreTools.Vsix.ProjectRoot]::Of('C:\x\y.cpp')"
using System;
using System.IO;

namespace Ivyware.TargetcoreTools.Vsix
{
    public static class ProjectRoot
    {
        /// <summary>
        /// Going up from the file, the first folder holding a .sln, .slnx or .git bounds the search.
        /// Within that span the OUTERMOST folder holding CMakePresets.json wins: a CMake folder opened
        /// with Open Folder (Calculator, or a copy of it under another repo) is indexed whole, and a
        /// vendored sub-project with presets of its own does not narrow the root. With no presets, the
        /// .sln/.git folder; with neither, the file's own folder. (Not .vscode: the user profile often
        /// has one.)
        /// </summary>
        public static string Of(string path)
        {
            string presets = null;
            for (DirectoryInfo d = new FileInfo(path).Directory; d != null; d = d.Parent)
            {
                try
                {
                    if (File.Exists(Path.Combine(d.FullName, "CMakePresets.json"))) presets = d.FullName;
                    if (d.GetFiles("*.sln").Length > 0 || d.GetFiles("*.slnx").Length > 0
                        || Directory.Exists(Path.Combine(d.FullName, ".git"))
                        || File.Exists(Path.Combine(d.FullName, ".git")))
                    {
                        return presets ?? d.FullName;
                    }
                }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
            return presets ?? Path.GetDirectoryName(path);
        }
    }
}
