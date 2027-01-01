package io.ionic.backgroundrunner.plugin;

import android.content.Context;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

// Class.forName in CapgoUpdater uses this optional plugin's class name to build a request.
// The mocked WorkManager only records the request and never instantiates the worker.
public abstract class RunnerWorker extends Worker {

    protected RunnerWorker(Context context, WorkerParameters params) {
        super(context, params);
    }
}
