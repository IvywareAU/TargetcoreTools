using System;
using System.IO;

namespace Ivyware.TargetcoreTools.Vsix
{
    internal static class Settings
    {
        /// <summary>TARGETCORE_JAVA, then JAVA_HOME\bin\java.exe, then java.exe on PATH (Java 25+, as for VS Code).</summary>
        public static string Java()
        {
            string configured = Environment.GetEnvironmentVariable("TARGETCORE_JAVA");
            if (!string.IsNullOrWhiteSpace(configured)) return configured;
            string home = Environment.GetEnvironmentVariable("JAVA_HOME");
            if (!string.IsNullOrWhiteSpace(home))
            {
                string candidate = System.IO.Path.Combine(home, "bin", "java.exe");
                if (File.Exists(candidate)) return candidate;
            }
            return "java.exe";
        }

        /// <summary>TARGETCORE_JAR, else the jar shipped in the VSIX.</summary>
        public static string Jar()
        {
            string configured = Environment.GetEnvironmentVariable("TARGETCORE_JAR");
            if (!string.IsNullOrWhiteSpace(configured)) return configured;
            string dir = System.IO.Path.GetDirectoryName(typeof(Settings).Assembly.Location);
            return System.IO.Path.Combine(dir, "server", "targetcore-tools.jar");
        }
    }

    internal static class Log
    {
        public static readonly string Path = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "TargetcoreTools.Vsix.log");
        private static readonly object Gate = new object();

        public static void Write(string line)
        {
            try
            {
                lock (Gate)
                {
                    File.AppendAllText(Path, DateTime.Now.ToString("HH:mm:ss.fff") + " " + line + Environment.NewLine);
                }
            }
            catch (IOException)
            {
                // Logging must never break the IDE.
            }
        }
    }
}
