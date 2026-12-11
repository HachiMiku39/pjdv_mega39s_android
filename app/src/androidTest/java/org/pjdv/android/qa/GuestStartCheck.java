package org.pjdv.android.qa;

import android.app.Application;
import android.app.Instrumentation;
import android.os.SystemClock;
import androidx.lifecycle.ViewModelProvider;
import androidx.lifecycle.ViewModelStore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.pjdv.android.GuestBootstrap;
import org.pjdv.android.GuestLaunchModel;
import org.pjdv.android.PreviewSession;

/** Runs the production game-start action without requiring a visible activity. */
final class GuestStartCheck {
    static String run(Instrumentation runner) throws InterruptedException {
        Application app = (Application)runner.getTargetContext().getApplicationContext();
        ViewModelStore store = new ViewModelStore();
        AtomicReference<GuestLaunchModel> model = new AtomicReference<>();
        try {
            runner.runOnMainSync(() -> {
                ViewModelProvider models = new ViewModelProvider(store, new ViewModelProvider.AndroidViewModelFactory(app));
                model.set(models.get(GuestLaunchModel.class));
                model.get().launch(models.get(PreviewSession.class),true);
            });
            AtomicBoolean finished = new AtomicBoolean();
            long deadline = SystemClock.elapsedRealtime() + 60_000;
            while (SystemClock.elapsedRealtime() < deadline) {
                runner.runOnMainSync(() -> finished.set(!model.get().getRunning()));
                if (finished.get()) break;
                Thread.sleep(80);
            }
            AtomicReference<GuestBootstrap.Result> result = new AtomicReference<>();
            runner.runOnMainSync(() -> result.set(model.get().getOutcome()));
            GuestBootstrap.Result r = result.get();
            if (r == null || r.instructions <= 0 || r.moduleCount < 2) {
                throw new IllegalStateException("No guest startup result");
            }
            return "scope=guest_startup\nmodules=" + r.moduleCount + "\ninstructions=" + r.instructions
                + "\nstop=" + r.stopReason + "\nservice=" + r.requestedService + "\nsvc=" + r.svc
                + "\nat=" + r.module + "+0x" + Long.toHexString(r.moduleOffset) + "\nhandled=" + r.handledServices
                + "\nipc=" + r.ipcCalls + "\nlogPackets=" + r.loggerPackets + "\nwatchedEntries=" + r.watchedEntries
                + "\nnnMain=" + r.mainEntries + "\nnvnBootstrap=" + r.nvnBootstrapCalls
                + "\nthreads=" + r.guestThreadCount + "\nactiveThread=" + r.currentGuestThreadId
                + "\nipcCommand=" + r.lastIpcCommand + "\nnvnSubmit=" + r.nvnSubmits
                + "\nnvnPresent=" + r.nvnPresentCalls + "\nnvnMatched=" + r.nvnMatchedPresents + "\n";
        } finally {
            runner.runOnMainSync(store::clear);
        }
    }
}
