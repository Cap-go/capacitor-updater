package ee.forgr.capacitor_updater;

// Mirror admission by the current queue when tests replace the static manager.
final class MockDownloadSubmission {

    private MockDownloadSubmission() {}

    static Object answer(org.mockito.invocation.InvocationOnMock inv) throws Throwable {
        if (inv.getMethod().getName().equals("enqueueDownload")) observe(inv);
        return org.mockito.Mockito.RETURNS_DEFAULTS.answer(inv);
    }

    static void observe(org.mockito.invocation.InvocationOnMock inv) {
        String name = DownloadWorkerManager.ObservedWork.name(inv.getArgument(2), inv.getArgument(5));
        inv.<java.util.function.Consumer<DownloadWorkerManager.ObservedWork>>getArgument(24).accept(
            new DownloadWorkerManager.ObservedWork(name, null)
        );
    }
}
