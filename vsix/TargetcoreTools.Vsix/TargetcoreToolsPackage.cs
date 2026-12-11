// The Visual Studio side of TargetCore Tools. It only starts targetcore-tools.jar; all logic lives in the jar.
using System;
using System.ComponentModel.Design;
using System.Runtime.InteropServices;
using System.Threading;
using Microsoft.VisualStudio.Shell;
using Task = System.Threading.Tasks.Task;

namespace Ivyware.TargetcoreTools.Vsix
{
    [PackageRegistration(UseManagedResourcesOnly = true, AllowsBackgroundLoading = true)]
    [Guid(PackageGuidString)]
    [ProvideMenuResource("Menus.ctmenu", 4)] // bump when the .vsct changes: VS re-merges menus only on a new version
    public sealed class TargetcoreToolsPackage : AsyncPackage
    {
        public const string PackageGuidString = "e91c1db9-e844-40e9-882a-38652cd15924";
        public static readonly Guid CommandSet = new Guid("3b9db758-580d-452d-8a67-879d97f791c7");
        public const int AttachNodeCommandId = 0x0100;
        public const int FindHandlersCommandId = 0x0101;
        public const int FindSendersCommandId = 0x0102;

        protected override async Task InitializeAsync(CancellationToken cancellationToken, IProgress<ServiceProgressData> progress)
        {
            await JoinableTaskFactory.SwitchToMainThreadAsync(cancellationToken);
            if (await GetServiceAsync(typeof(IMenuCommandService)) is OleMenuCommandService commands)
            {
                var attach = new AttachCommand(this);
                commands.AddCommand(new MenuCommand((s, e) => attach.Execute(), new CommandID(CommandSet, AttachNodeCommandId)));
                // Phase 6 step 2: Find Handlers / Find Senders on the editor's context menu.
                commands.AddCommand(new MenuCommand((s, e) => _ = JoinableTaskFactory.RunAsync(() => FindSites.RunAsync(this, "handlers")),
                    new CommandID(CommandSet, FindHandlersCommandId)));
                commands.AddCommand(new MenuCommand((s, e) => _ = JoinableTaskFactory.RunAsync(() => FindSites.RunAsync(this, "senders")),
                    new CommandID(CommandSet, FindSendersCommandId)));
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) LanguageService.Instance.Shutdown();
            base.Dispose(disposing);
        }
    }
}
